package com.papi.nova.launcherexport

import java.util.Locale

/**
 * Pegasus's side of the export: `metadata.pegasus.txt` beside the entries. Each game launches
 * Nova with the host and app extras home-screen shortcuts already use, so Pegasus never has to
 * hand a file over; the collection's own launch line covers entries without a game block.
 *
 * Only Nova's collection and the game blocks marked with this host's `x-nova-host` are rewritten.
 * Other hosts' games, and anything the user wrote, are kept as they were, in their place.
 */
object NovaLauncherPegasus {
    const val METADATA_FILE = "metadata.pegasus.txt"
    const val MEDIA_DIR = "media"
    const val BOX_FRONT_FILE = "boxFront.jpg"
    const val MAX_BYTES = 2 * 1024 * 1024

    private const val KEY_HOST = "x-nova-host"
    private const val KEY_APP = "x-nova-app"
    private const val KEY_COLLECTION = "x-nova-collection"
    private val HEADER = listOf(
        "# Games streamed with Nova. Nova rewrites its own collection and the games marked x-nova-host",
        "# when you export again; anything else in this file is kept as written.",
    )
    private val ENTRY_START = Regex("^(collection|game)\\s*:", RegexOption.IGNORE_CASE)

    data class Game(
        val hostUuid: String,
        val appUuid: String,
        val appId: Int,
        val title: String,
        val fileName: String,
        /** Relative to the metadata file, or null when the game has no cover. */
        val boxFront: String?,
    )

    /** Where a game's cover goes, relative to the entries folder. */
    fun boxFrontPath(entryBaseName: String): List<String> = listOf(MEDIA_DIR, entryBaseName, BOX_FRONT_FILE)

    fun collectionBlock(packageName: String): List<String> = listOf(
        "collection: Nova",
        "shortname: ${NovaLauncherTarget.FOLDER_NAME}",
        "extensions: art",
        "launch: am start -n ${NovaLauncherTarget.component(packageName)} -a android.intent.action.VIEW " +
            "--grant-read-uri-permission -d {file.uri}",
        "$KEY_COLLECTION: launchers",
    )

    fun gameBlock(game: Game, packageName: String): List<String> {
        val host = requireNotNull(NovaLauncherEntry.normalizeUuid(game.hostUuid)) { "host is not a UUID" }
        val app = requireNotNull(NovaLauncherEntry.normalizeUuid(game.appUuid)) { "app is not a UUID" }
        val launch = buildString {
            append("launch: am start -n ").append(NovaLauncherTarget.component(packageName))
            append(" -e UUID ").append(host)
            append(" -e AppUUID ").append(app)
            if (game.appId > 0) append(" -e AppId ").append(game.appId)
        }
        val title = NovaLauncherEntry.singleLine(game.title).ifEmpty { game.fileName.removeSuffix(NovaLauncherEntry.EXTENSION) }
        return listOfNotNull(
            "game: $title",
            "file: ${NovaLauncherEntry.singleLine(game.fileName)}",
            launch,
            game.boxFront?.let { "assets.box_front: ${NovaLauncherEntry.singleLine(it)}" },
            "$KEY_HOST: $host",
            "$KEY_APP: $app",
        )
    }

    private class Entry(val lines: List<String>) {
        private fun value(key: String): String? = lines.firstNotNullOfOrNull { line ->
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().lowercase(Locale.ROOT) == key && !line[0].isWhitespace()) {
                line.substring(colon + 1).trim()
            } else {
                null
            }
        }

        val isNovaCollection: Boolean get() = lines.first().trim().lowercase(Locale.ROOT).startsWith("collection") &&
            value(KEY_COLLECTION) != null
        val host: String? get() = NovaLauncherEntry.normalizeUuid(value(KEY_HOST))
        val app: String? get() = NovaLauncherEntry.normalizeUuid(value(KEY_APP))
    }

    /**
     * [existing] with Nova's collection refreshed and [games] written for [hostUuid]: a game
     * already in the file is replaced where it stands, a new one is added at the end. Games of
     * this host that were not exported this time are left, as their entry files are.
     */
    fun merge(existing: String?, hostUuid: String, games: List<Game>, packageName: String): String {
        val host = requireNotNull(NovaLauncherEntry.normalizeUuid(hostUuid)) { "host is not a UUID" }
        val fresh = LinkedHashMap<String, List<String>>()
        for (game in games) fresh[requireNotNull(NovaLauncherEntry.normalizeUuid(game.appUuid))] = gameBlock(game, packageName)

        val lines = existing?.removePrefix("\uFEFF")?.split('\n')?.map { it.removeSuffix("\r") }.orEmpty()
        val preamble = ArrayList<String>()
        val entries = ArrayList<Entry>()
        var current: ArrayList<String>? = null
        for (line in lines) {
            if (ENTRY_START.containsMatchIn(line)) {
                current?.let { entries += Entry(it) }
                current = arrayListOf(line)
            } else if (current != null) {
                current += line
            } else {
                preamble += line
            }
        }
        current?.let { entries += Entry(it) }

        val out = ArrayList<String>()
        out += HEADER
        out += ""
        val userPreamble = preamble.filterNot { it in HEADER }.trimBlankEdges()
        if (userPreamble.isNotEmpty()) {
            out += userPreamble
            out += ""
        }
        out += collectionBlock(packageName)
        out += ""
        val exported = fresh.keys.toSet()
        for (entry in entries) {
            if (entry.isNovaCollection) continue
            val app = entry.app
            if (entry.host == host && app != null && app in exported) {
                // The first block for a game is replaced in place; a repeat of it is dropped.
                fresh.remove(app)?.let { out += it; out += "" }
                continue
            }
            out += entry.lines.trimBlankEdges()
            out += ""
        }
        for (block in fresh.values) {
            out += block
            out += ""
        }
        return out.joinToString("\n").trimEnd('\n') + "\n"
    }

    private fun List<String>.trimBlankEdges(): List<String> =
        dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
}
