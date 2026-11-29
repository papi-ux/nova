package com.papi.nova.launcherexport

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Writes one host's games into a launcher's folder, and keeps them current on the next run.
 *
 * Each game's entry is found again by what it names, the paired host and the app's stable UUID,
 * never by file name: a renamed game keeps its entry, which takes the new name when that is free,
 * and a run with nothing new changes nothing. A file that is not this host's entry is never
 * written: another host's, one the user made, or one that does not parse. Covers are replaced only
 * while they are still the bytes Nova wrote ([NovaLauncherExportManifest]). A failure on one game
 * is reported and the next goes on; [cancel] stops after the game in hand, and what was written
 * stays, with the launcher's configuration and the record brought up to date for it.
 */
class NovaLauncherExporter(
    private val target: NovaLauncherTarget,
    hostUuid: String,
    private val hostName: String,
    private val packageName: String,
    private val entries: NovaLauncherDocumentStore,
    /** The ES-DE folder, when the user picked one; ES-DE only. */
    private val esDe: NovaLauncherDocumentStore? = null,
    /** A game's cover as JPEG bytes, or null when the host has none. */
    private val artwork: suspend (NovaLauncherGame) -> ByteArray? = { null },
) {
    private val hostUuid: String = requireNotNull(NovaLauncherEntry.normalizeUuid(hostUuid)) { "host is not a UUID" }
    private val cancelRequested = AtomicBoolean(false)

    init {
        NovaLauncherTarget.requirePackage(packageName)
    }

    /** Stops after the game in hand. */
    fun cancel() {
        cancelRequested.set(true)
    }

    suspend fun export(
        games: List<NovaLauncherGame>,
        onProgress: (NovaLauncherExportProgress) -> Unit = {},
    ): NovaLauncherExportReport {
        val ordered = games
            .mapNotNull { game -> NovaLauncherEntry.normalizeUuid(game.appUuid)?.let { game.copy(appUuid = it) } }
            .distinctBy { it.appUuid }
            .sortedWith(compareBy({ NovaLauncherEntry.fileBaseName(it.name).lowercase(Locale.ROOT) }, { it.appUuid }))
        val run = Run(ordered.size)
        val dir = try {
            entriesFolder()
        } catch (e: NovaLauncherStoreException) {
            return run.report(problem = e.problem)
        } catch (e: IOException) {
            return run.report(problem = NovaLauncherExportProblem.PROVIDER)
        }

        val folder = Folder(entries, dir)
        val existing = try {
            folder.scanEntries()
        } catch (e: NovaLauncherStoreException) {
            return run.report(problem = e.problem)
        } catch (e: IOException) {
            return run.report(problem = NovaLauncherExportProblem.PROVIDER)
        }
        if (!dir.canCreate && existing.byApp.isEmpty() && existing.byAppId.isEmpty()) {
            return run.report(problem = NovaLauncherExportProblem.READ_ONLY)
        }

        val manifest = readManifest(folder)
        if (target == NovaLauncherTarget.ES_DE && esDe != null) run.config = mergeEsDeConfig(esDe)
        val esDeCovers = if (target == NovaLauncherTarget.ES_DE && esDe != null) {
            try {
                Folder(esDe, esDe.root()).resolveDirs(NovaLauncherEsDe.COVERS_DIR, create = true)?.let { Folder(esDe, it) }
            } catch (e: IOException) {
                null
            }.also { if (it == null) run.coverFailures++ }
        } else {
            null
        }

        try {
            for ((index, game) in ordered.withIndex()) {
                if (cancelRequested.get() || !currentCoroutineContext().isActive) {
                    run.cancelled = true
                    break
                }
                onProgress(NovaLauncherExportProgress(index, ordered.size, game.name))
                val outcome = try {
                    writeEntry(folder, existing, game, run)
                } catch (e: NovaLauncherStoreException) {
                    if (e.problem == NovaLauncherExportProblem.ACCESS_LOST || e.problem == NovaLauncherExportProblem.MISSING) {
                        run.problem = e.problem
                        run.failures += NovaLauncherExportFailure(game.name, e.problem)
                        break
                    }
                    run.failures += NovaLauncherExportFailure(game.name, e.problem)
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    run.failures += NovaLauncherExportFailure(game.name, NovaLauncherExportProblem.PROVIDER)
                    null
                }
                run.processed = index + 1
                if (outcome == null) continue
                run.written += game to outcome
                if (target == NovaLauncherTarget.PEGASUS) {
                    syncCover(folder, NovaLauncherExportManifest.Tree.ENTRIES, game, outcome, manifest, run) { base ->
                        NovaLauncherPegasus.boxFrontPath(base)
                    }
                } else if (esDeCovers != null) {
                    syncCover(esDeCovers, NovaLauncherExportManifest.Tree.ES_DE, game, outcome, manifest, run) { base ->
                        NovaLauncherEsDe.COVERS_DIR + "$base.jpg"
                    }
                }
            }
            onProgress(NovaLauncherExportProgress(run.processed, ordered.size, null))
        } finally {
            withContext(NonCancellable) {
                // Each step stands alone: a provider that fails the metadata in some unexpected way
                // must not also lose the record of the covers this run wrote.
                if (target == NovaLauncherTarget.PEGASUS && run.written.isNotEmpty()) {
                    run.config = try {
                        writePegasus(folder, run)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        NovaLauncherConfigResult.Failed(NovaLauncherExportProblem.PROVIDER, NovaLauncherPegasus.METADATA_FILE)
                    }
                }
                try {
                    writeManifest(folder, manifest)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // As for an I/O failure: the covers stay, and the next run treats them as the user's.
                }
            }
        }
        currentCoroutineContext().ensureActive()
        return run.report()
    }

    /** The `nova` folder under the one picked, or the picked folder itself when it is `nova`. */
    private fun entriesFolder(): NovaLauncherDocument {
        val root = entries.root()
        if (!root.isDirectory) throw NovaLauncherStoreException(NovaLauncherExportProblem.PROVIDER, "not a folder")
        if (root.name.equals(NovaLauncherTarget.FOLDER_NAME, ignoreCase = true)) return root
        val child = entries.list(root).firstOrNull { it.name.equals(NovaLauncherTarget.FOLDER_NAME, ignoreCase = true) }
        return when {
            child == null && !root.canCreate -> throw NovaLauncherStoreException(NovaLauncherExportProblem.READ_ONLY, "read-only")
            child == null -> entries.createDirectory(root, NovaLauncherTarget.FOLDER_NAME).also {
                if (!it.isDirectory) throw NovaLauncherStoreException(NovaLauncherExportProblem.PROVIDER, "not a folder")
            }
            child.isDirectory -> child
            else -> throw NovaLauncherStoreException(NovaLauncherExportProblem.NAME_IN_USE, "a file is in the way")
        }
    }

    /** This host's entries already in the folder, by the app they open, with what they say now. */
    private class Existing(
        val byApp: Map<String, NovaLauncherDocument>,
        val byAppId: Map<Int, NovaLauncherDocument>,
        val text: Map<String, String>,
    ) {
        fun of(game: NovaLauncherGame): NovaLauncherDocument? =
            byApp[game.appUuid] ?: byAppId[game.appId].takeIf { game.appId > 0 }
    }

    private fun Folder.scanEntries(): Existing {
        val byApp = HashMap<String, NovaLauncherDocument>()
        val byAppId = HashMap<Int, NovaLauncherDocument>()
        val text = HashMap<String, String>()
        for (doc in children(dir).sortedBy { it.name.lowercase(Locale.ROOT) }) {
            if (doc.isDirectory || !doc.name.endsWith(NovaLauncherEntry.EXTENSION, ignoreCase = true)) continue
            // A file that cannot be read is not counted as this host's: its name stays taken.
            val bytes = try {
                store.read(doc, NovaLauncherEntry.MAX_BYTES)
            } catch (e: NovaLauncherStoreException) {
                if (e.problem == NovaLauncherExportProblem.ACCESS_LOST || e.problem == NovaLauncherExportProblem.MISSING) throw e
                null
            } catch (e: IOException) {
                null
            }
            val content = decodeUtf8(bytes) ?: continue
            val identity = (NovaLauncherEntry.parse(content) as? NovaLauncherEntry.Parsed.Entry)?.identity ?: continue
            if (identity.hostUuid != hostUuid) continue
            text[doc.id] = content
            if (identity.appUuid != null) {
                byApp.getOrPut(identity.appUuid) { doc }
            } else {
                byAppId.getOrPut(identity.appId) { doc }
            }
        }
        return Existing(byApp, byAppId, text)
    }

    /** The entry Nova left for one game: its file, and the name it had before, when renamed now. */
    private class Written(val doc: NovaLauncherDocument, val previousName: String?) {
        val baseName: String get() = baseOf(doc.name)
        val previousBaseName: String? get() = previousName?.let(::baseOf)

        private fun baseOf(name: String): String =
            if (name.endsWith(NovaLauncherEntry.EXTENSION, ignoreCase = true)) name.dropLast(NovaLauncherEntry.EXTENSION.length) else name
    }

    private fun writeEntry(folder: Folder, existing: Existing, game: NovaLauncherGame, run: Run): Written {
        val content = NovaLauncherEntry.serialize(hostUuid, hostName, game)
        val bytes = content.toByteArray(Charsets.UTF_8)
        val current = existing.of(game)
        if (current == null) {
            val name = folder.freeName(game, keep = null)
                ?: throw NovaLauncherStoreException(NovaLauncherExportProblem.NAME_IN_USE, "no free name")
            if (!folder.dir.canCreate) throw NovaLauncherStoreException(NovaLauncherExportProblem.READ_ONLY, "read-only")
            val created = folder.createFile(name, ENTRY_MIME, bytes)
            if (!created.name.endsWith(NovaLauncherEntry.EXTENSION, ignoreCase = true)) {
                // A provider that renamed it past .art made a file no launcher would list.
                folder.delete(folder.dir, created)
                throw NovaLauncherStoreException(NovaLauncherExportProblem.PROVIDER, "renamed by the provider")
            }
            run.added++
            return Written(created, previousName = null)
        }

        var doc = current
        var previous: String? = null
        val wanted = folder.freeName(game, keep = current.name)
        if (wanted != null && !wanted.equals(current.name, ignoreCase = true) && current.canRename) {
            val renamed = try {
                folder.rename(current, wanted)
            } catch (e: NovaLauncherStoreException) {
                if (e.problem == NovaLauncherExportProblem.ACCESS_LOST || e.problem == NovaLauncherExportProblem.MISSING) throw e
                null
            } catch (e: IOException) {
                null
            }
            if (renamed != null) {
                doc = renamed
                previous = current.name
            }
        }
        if (existing.text[current.id] == content) {
            if (previous != null) run.updated++ else run.unchanged++
        } else {
            if (!doc.writable) throw NovaLauncherStoreException(NovaLauncherExportProblem.READ_ONLY, "read-only")
            folder.store.write(doc, bytes)
            run.updated++
        }
        if (previous != null) run.renamed++
        return Written(doc, previous)
    }

    /**
     * Writes [game]'s cover where [pathFor] puts it, unless a cover Nova does not own is there; then
     * removes the one Nova wrote under the entry's previous name, if it is still Nova's. A cover is
     * Nova's only while the manifest records it for this host's game and its bytes still match, so a
     * user's cover is neither read nor replaced, and no artwork is fetched for a game that keeps one.
     */
    private suspend fun syncCover(
        folder: Folder,
        tree: NovaLauncherExportManifest.Tree,
        game: NovaLauncherGame,
        written: Written,
        manifest: NovaLauncherExportManifest,
        run: Run,
        pathFor: (String) -> List<String>,
    ) {
        val path = pathFor(written.baseName)
        val relative = if (tree == NovaLauncherExportManifest.Tree.ES_DE) path.drop(NovaLauncherEsDe.COVERS_DIR.size) else path
        try {
            val name = relative.last()
            val parent = folder.resolveDirs(relative.dropLast(1), create = false)
            val present = parent?.let { folder.child(it, name) }
            when {
                present != null -> {
                    run.coverPresent += game.appUuid
                    val record = ownRecord(manifest, tree, path, game)
                    val now = record?.let { folder.store.read(present, MAX_COVER_BYTES) }
                    if (record == null || now == null || NovaLauncherExportManifest.sha256(now) != record.sha256) {
                        run.coversKept++
                    } else {
                        val bytes = artworkOf(game)
                        val sha = bytes?.let(NovaLauncherExportManifest::sha256)
                        when {
                            bytes == null -> run.coversUnavailable++
                            sha == record.sha256 -> Unit
                            !present.writable -> run.coverFailures++
                            else -> {
                                folder.store.write(present, bytes)
                                manifest.put(NovaLauncherExportManifest.ArtRecord(tree, path, sha!!, hostUuid, game.appUuid))
                                run.coversWritten++
                            }
                        }
                    }
                }
                parent != null && folder.hasOtherImage(parent, name) -> run.coversKept++
                else -> {
                    val bytes = artworkOf(game)
                    val dir = if (bytes == null) null else parent ?: folder.resolveDirs(relative.dropLast(1), create = true)
                    when {
                        bytes == null -> run.coversUnavailable++
                        dir != null && dir.canCreate -> {
                            folder.createFile(name, COVER_MIME, bytes, dir)
                            manifest.put(
                                NovaLauncherExportManifest.ArtRecord(tree, path, NovaLauncherExportManifest.sha256(bytes), hostUuid, game.appUuid),
                            )
                            run.coversWritten++
                            run.coverPresent += game.appUuid
                        }
                        else -> run.coverFailures++
                    }
                }
            }
            val previousBase = written.previousBaseName
            if (previousBase != null) removeOwnCover(folder, tree, pathFor(previousBase), manifest, game)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            run.coverFailures++
        }
    }

    /** The manifest's record at [path], when it is for this host's [game]; another host's or app's is not Nova's here. */
    private fun ownRecord(
        manifest: NovaLauncherExportManifest,
        tree: NovaLauncherExportManifest.Tree,
        path: List<String>,
        game: NovaLauncherGame,
    ): NovaLauncherExportManifest.ArtRecord? =
        manifest[tree, path]?.takeIf { it.hostUuid == hostUuid && it.appUuid == game.appUuid }

    /** [game]'s cover from the host, or null when it has none or loading it failed. */
    private suspend fun artworkOf(game: NovaLauncherGame): ByteArray? = try {
        artwork(game)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun removeOwnCover(
        folder: Folder,
        tree: NovaLauncherExportManifest.Tree,
        path: List<String>,
        manifest: NovaLauncherExportManifest,
        game: NovaLauncherGame,
    ) {
        val record = ownRecord(manifest, tree, path, game) ?: return
        val relative = if (tree == NovaLauncherExportManifest.Tree.ES_DE) path.drop(NovaLauncherEsDe.COVERS_DIR.size) else path
        val parent = folder.resolveDirs(relative.dropLast(1), create = false)
        val doc = parent?.let { folder.child(it, relative.last()) }
        if (doc == null) {
            manifest.remove(tree, path)
            return
        }
        val now = folder.store.read(doc, MAX_COVER_BYTES) ?: return
        if (NovaLauncherExportManifest.sha256(now) != record.sha256) return
        if (doc.canDelete && folder.delete(parent, doc)) manifest.remove(tree, path)
    }

    private fun mergeEsDeConfig(store: NovaLauncherDocumentStore): NovaLauncherConfigResult = try {
        val folder = Folder(store, store.root())
        val custom = folder.resolveDirs(listOf(NovaLauncherEsDe.CUSTOM_SYSTEMS_DIR), create = true)
            ?: throw NovaLauncherStoreException(NovaLauncherExportProblem.READ_ONLY, "read-only")
        val systems = mergeTextFile(folder, custom, NovaLauncherEsDe.SYSTEMS_FILE, NovaLauncherEsDe.MAX_BYTES) {
            NovaLauncherEsDe.mergeSystems(it)
        }
        val rules = mergeTextFile(folder, custom, NovaLauncherEsDe.FIND_RULES_FILE, NovaLauncherEsDe.MAX_BYTES) {
            NovaLauncherEsDe.mergeFindRules(it, NovaLauncherTarget.packagesFor(packageName))
        }
        listOf(systems, rules).firstOrNull { it !is NovaLauncherConfigResult.Written } ?: systems
    } catch (e: NovaLauncherStoreException) {
        NovaLauncherConfigResult.Failed(e.problem, null)
    } catch (e: IOException) {
        NovaLauncherConfigResult.Failed(NovaLauncherExportProblem.PROVIDER, null)
    } catch (e: RuntimeException) {
        // ES-DE's system is optional to the games: a provider failing unexpectedly here reports it.
        NovaLauncherConfigResult.Failed(NovaLauncherExportProblem.PROVIDER, null)
    }

    private fun writePegasus(folder: Folder, run: Run): NovaLauncherConfigResult = try {
        val games = run.written.map { (game, written) ->
            NovaLauncherPegasus.Game(
                hostUuid = hostUuid,
                appUuid = game.appUuid,
                appId = game.appId,
                title = game.name,
                fileName = written.doc.name,
                boxFront = NovaLauncherPegasus.boxFrontPath(written.baseName).joinToString("/")
                    .takeIf { game.appUuid in run.coverPresent },
            )
        }
        mergeTextFile(folder, folder.dir, NovaLauncherPegasus.METADATA_FILE, NovaLauncherPegasus.MAX_BYTES) { existing ->
            NovaLauncherEsDe.Merge.Merged(NovaLauncherPegasus.merge(existing, hostUuid, games, packageName))
        }
    } catch (e: NovaLauncherStoreException) {
        NovaLauncherConfigResult.Failed(e.problem, NovaLauncherPegasus.METADATA_FILE)
    } catch (e: IOException) {
        NovaLauncherConfigResult.Failed(NovaLauncherExportProblem.PROVIDER, NovaLauncherPegasus.METADATA_FILE)
    }

    /** Reads [name], merges it, and writes it back only when the merge changed it. */
    private fun mergeTextFile(
        folder: Folder,
        dir: NovaLauncherDocument,
        name: String,
        maxBytes: Int,
        merge: (String?) -> NovaLauncherEsDe.Merge,
    ): NovaLauncherConfigResult {
        val doc = folder.child(dir, name)
        val before = if (doc == null) {
            null
        } else {
            decodeUtf8(folder.store.read(doc, maxBytes))
                ?: return NovaLauncherConfigResult.Failed(NovaLauncherExportProblem.PROVIDER, name)
        }
        return when (val merged = merge(before)) {
            is NovaLauncherEsDe.Merge.Refused -> NovaLauncherConfigResult.Refused(name, merged.reason)
            is NovaLauncherEsDe.Merge.Merged -> {
                if (merged.text != before) {
                    val bytes = merged.text.toByteArray(Charsets.UTF_8)
                    when {
                        doc == null && !dir.canCreate -> return NovaLauncherConfigResult.Failed(NovaLauncherExportProblem.READ_ONLY, name)
                        doc == null -> folder.createFile(name, TEXT_MIME, bytes, dir)
                        !doc.writable -> return NovaLauncherConfigResult.Failed(NovaLauncherExportProblem.READ_ONLY, name)
                        else -> folder.store.write(doc, bytes)
                    }
                }
                NovaLauncherConfigResult.Written
            }
        }
    }

    private fun readManifest(folder: Folder): NovaLauncherExportManifest = try {
        val doc = folder.child(folder.dir, NovaLauncherExportManifest.FILE_NAME)
        NovaLauncherExportManifest.parse(doc?.let { decodeUtf8(folder.store.read(it, NovaLauncherExportManifest.MAX_BYTES)) })
    } catch (e: IOException) {
        NovaLauncherExportManifest()
    }

    private fun writeManifest(folder: Folder, manifest: NovaLauncherExportManifest) {
        try {
            val doc = folder.child(folder.dir, NovaLauncherExportManifest.FILE_NAME)
            val text = manifest.serialize()
            if (doc == null && manifest.records.isEmpty()) return
            val before = doc?.let { decodeUtf8(folder.store.read(it, NovaLauncherExportManifest.MAX_BYTES)) }
            if (before == text) return
            val bytes = text.toByteArray(Charsets.UTF_8)
            when {
                doc == null -> if (folder.dir.canCreate) folder.createFile(NovaLauncherExportManifest.FILE_NAME, TEXT_MIME, bytes, folder.dir)
                doc.writable -> folder.store.write(doc, bytes)
            }
        } catch (e: IOException) {
            // The covers stay; without the record the next run treats them as the user's and keeps them.
        }
    }

    /** One folder tree, with each listing read once and kept current as the export changes it. */
    private inner class Folder(val store: NovaLauncherDocumentStore, val dir: NovaLauncherDocument) {
        private val listings = HashMap<String, MutableList<NovaLauncherDocument>>()

        /** Names in the entries folder, held for the games of this run as they are chosen. */
        private val taken = HashSet<String>()

        fun children(parent: NovaLauncherDocument): MutableList<NovaLauncherDocument> =
            listings.getOrPut(parent.id) { store.list(parent).toMutableList() }

        fun child(parent: NovaLauncherDocument, name: String): NovaLauncherDocument? =
            children(parent).firstOrNull { it.name.equals(name, ignoreCase = true) }

        fun hasOtherImage(parent: NovaLauncherDocument, name: String): Boolean {
            val base = name.substringBeforeLast('.')
            return children(parent).any { doc ->
                !doc.isDirectory && doc.name.substringBeforeLast('.').equals(base, ignoreCase = true) &&
                    doc.name.substringAfterLast('.', "").lowercase(Locale.ROOT) in IMAGE_EXTENSIONS
            }
        }

        /** Walks (and, with [create], makes) [path] under [dir]; null when a step is missing or is a file. */
        fun resolveDirs(path: List<String>, create: Boolean): NovaLauncherDocument? {
            var at = dir
            for (segment in path) {
                val next = child(at, segment)
                at = when {
                    next != null && next.isDirectory -> next
                    next != null -> return null
                    !create || !at.canCreate -> return null
                    else -> store.createDirectory(at, segment).also { children(at) += it }
                }
            }
            return at
        }

        fun freeName(game: NovaLauncherGame, keep: String?): String? {
            if (taken.isEmpty()) children(dir).forEach { taken += it.name.lowercase(Locale.ROOT) }
            for (base in NovaLauncherEntry.candidateBaseNames(game, hostName)) {
                val name = base + NovaLauncherEntry.EXTENSION
                if (keep != null && name.equals(keep, ignoreCase = true)) return keep
                if (name.lowercase(Locale.ROOT) !in taken) return name
            }
            return keep
        }

        /** Creates [name] in [parent] with [bytes]; a file left half-written is removed again. */
        fun createFile(
            name: String,
            mimeType: String,
            bytes: ByteArray,
            parent: NovaLauncherDocument = dir,
        ): NovaLauncherDocument {
            val created = store.createFile(parent, name, mimeType)
            children(parent) += created
            if (parent.id == dir.id) taken += created.name.lowercase(Locale.ROOT)
            try {
                store.write(created, bytes)
            } catch (e: IOException) {
                delete(parent, created)
                throw e
            } catch (e: RuntimeException) {
                delete(parent, created)
                throw e
            }
            return created
        }

        fun rename(doc: NovaLauncherDocument, name: String): NovaLauncherDocument? {
            val renamed = store.rename(doc, name) ?: return null
            val list = children(dir)
            list.removeAll { it.id == doc.id }
            list += renamed
            taken -= doc.name.lowercase(Locale.ROOT)
            taken += renamed.name.lowercase(Locale.ROOT)
            return renamed
        }

        fun delete(parent: NovaLauncherDocument, doc: NovaLauncherDocument): Boolean {
            val deleted = store.delete(doc)
            if (deleted) {
                children(parent).removeAll { it.id == doc.id }
                if (parent.id == dir.id) taken -= doc.name.lowercase(Locale.ROOT)
            }
            return deleted
        }
    }

    private inner class Run(val total: Int) {
        var processed = 0
        var added = 0
        var updated = 0
        var unchanged = 0
        var renamed = 0
        var coversWritten = 0
        var coversKept = 0
        var coversUnavailable = 0
        var coverFailures = 0
        var cancelled = false
        var problem: NovaLauncherExportProblem? = null
        var config: NovaLauncherConfigResult? = null
        val failures = ArrayList<NovaLauncherExportFailure>()
        val written = ArrayList<Pair<NovaLauncherGame, Written>>()
        val coverPresent = HashSet<String>()

        fun report(problem: NovaLauncherExportProblem? = this.problem) = NovaLauncherExportReport(
            target = target,
            total = total,
            processed = processed,
            added = added,
            updated = updated,
            unchanged = unchanged,
            renamed = renamed,
            failures = failures.toList(),
            coversWritten = coversWritten,
            coversKept = coversKept,
            coversUnavailable = coversUnavailable,
            coverFailures = coverFailures,
            config = config,
            cancelled = cancelled,
            problem = problem,
        )
    }

    companion object {
        private const val ENTRY_MIME = "application/octet-stream"

        // A provider names a file by its MIME type's extension unless it is octet-stream, which
        // keeps the name exactly; .xml, .txt and .tsv must not grow a second extension.
        private const val TEXT_MIME = "application/octet-stream"
        private const val COVER_MIME = "image/jpeg"
        private const val MAX_COVER_BYTES = 16 * 1024 * 1024
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")

        /** Strict UTF-8: a file that is not text is not one of ours. */
        internal fun decodeUtf8(bytes: ByteArray?): String? {
            bytes ?: return null
            return try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            } catch (e: CharacterCodingException) {
                null
            }
        }
    }
}

data class NovaLauncherExportProgress(val completed: Int, val total: Int, val current: String?)

data class NovaLauncherExportFailure(val gameName: String, val problem: NovaLauncherExportProblem)

/** How the launcher's own configuration fared: ES-DE's custom system, or Pegasus's metadata. */
sealed interface NovaLauncherConfigResult {
    data object Written : NovaLauncherConfigResult

    /** The file was there but Nova could not read it safely, so it was left unchanged. */
    data class Refused(val file: String, val reason: String) : NovaLauncherConfigResult

    data class Failed(val problem: NovaLauncherExportProblem, val file: String?) : NovaLauncherConfigResult
}

data class NovaLauncherExportReport(
    val target: NovaLauncherTarget,
    val total: Int,
    val processed: Int,
    val added: Int,
    val updated: Int,
    val unchanged: Int,
    /** Of [updated], the entries that took a game's new name. */
    val renamed: Int,
    val failures: List<NovaLauncherExportFailure>,
    val coversWritten: Int,
    /** Covers already there that Nova did not write, left as they are. */
    val coversKept: Int,
    val coversUnavailable: Int,
    val coverFailures: Int,
    val config: NovaLauncherConfigResult?,
    val cancelled: Boolean,
    /** Set when the folder itself could not be used; what was written before it stays. */
    val problem: NovaLauncherExportProblem?,
)
