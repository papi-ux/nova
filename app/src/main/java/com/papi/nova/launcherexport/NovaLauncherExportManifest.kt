package com.papi.nova.launcherexport

import java.security.MessageDigest

/**
 * What the export remembers about the covers it wrote: where, for which game, and the SHA-256 of
 * the bytes. A cover is Nova's to replace or remove only while its bytes still match; one the
 * user replaced, or one Nova never wrote, is theirs and is left alone. Entries need no record:
 * each names its host and app itself.
 *
 * Kept as a small tab-separated file beside the entries, so it travels with the folder. It is read
 * as untrusted: a line that does not parse, or a path outside the two places covers go, is ignored.
 */
class NovaLauncherExportManifest(records: Collection<ArtRecord> = emptyList()) {
    enum class Tree(val id: String) {
        /** The folder holding the entries, for Pegasus's covers. */
        ENTRIES("entries"),

        /** The ES-DE folder, for its covers. */
        ES_DE("esde"),
    }

    data class ArtRecord(
        val tree: Tree,
        val path: List<String>,
        val sha256: String,
        val hostUuid: String,
        val appUuid: String,
    ) {
        val key: String get() = key(tree, path)
    }

    private val byPath = LinkedHashMap<String, ArtRecord>().apply { records.forEach { put(it.key, it) } }

    val records: Collection<ArtRecord> get() = byPath.values

    operator fun get(tree: Tree, path: List<String>): ArtRecord? = byPath[key(tree, path)]

    fun put(record: ArtRecord) {
        require(isArtPath(record.tree, record.path)) { "not a cover path" }
        byPath[record.key] = record
    }

    fun remove(tree: Tree, path: List<String>) {
        byPath.remove(key(tree, path))
    }

    fun serialize(): String = buildString {
        append(HEADER).append('\n')
        append("v\t").append(VERSION).append('\n')
        for (record in byPath.values) {
            append("art\t").append(record.tree.id)
            append('\t').append(record.path.joinToString("/") { encode(it) })
            append('\t').append(record.sha256)
            append('\t').append(record.hostUuid)
            append('\t').append(record.appUuid)
            append('\n')
        }
    }

    companion object {
        const val FILE_NAME = "nova-launcher-export.tsv"
        const val MAX_BYTES = 1024 * 1024
        private const val VERSION = 1
        private const val HEADER =
            "# Nova launcher export: the covers Nova wrote, so it never replaces yours. Safe to delete."
        private val SHA256 = Regex("^[0-9a-f]{64}$")

        private fun key(tree: Tree, path: List<String>) = tree.id + ":" + path.joinToString("/")

        fun parse(text: String?): NovaLauncherExportManifest {
            val manifest = NovaLauncherExportManifest()
            if (text == null || text.length > MAX_BYTES) return manifest
            for (line in text.split('\n')) {
                val fields = line.removeSuffix("\r").split('\t')
                if (fields.size != 6 || fields[0] != "art") continue
                val tree = Tree.entries.firstOrNull { it.id == fields[1] } ?: continue
                val path = fields[2].split('/').map { decode(it) ?: "" }
                val sha = fields[3].takeIf { SHA256.matches(it) } ?: continue
                val host = NovaLauncherEntry.normalizeUuid(fields[4]) ?: continue
                val app = NovaLauncherEntry.normalizeUuid(fields[5]) ?: continue
                if (!isArtPath(tree, path)) continue
                manifest.byPath[key(tree, path)] = ArtRecord(tree, path, sha, host, app)
            }
            return manifest
        }

        /** Only the two places covers go, with one plain file-name segment for the game. */
        fun isArtPath(tree: Tree, path: List<String>): Boolean = when (tree) {
            Tree.ENTRIES -> path.size == 3 && path[0] == NovaLauncherPegasus.MEDIA_DIR &&
                isPlainSegment(path[1]) && path[2] == NovaLauncherPegasus.BOX_FRONT_FILE
            Tree.ES_DE -> path.size == NovaLauncherEsDe.COVERS_DIR.size + 1 &&
                path.subList(0, NovaLauncherEsDe.COVERS_DIR.size) == NovaLauncherEsDe.COVERS_DIR &&
                isPlainSegment(path.last()) && path.last().endsWith(".jpg")
        }

        fun isPlainSegment(segment: String): Boolean =
            segment.isNotEmpty() && segment != "." && segment != ".." && segment.length <= 255 &&
                segment.none { it == '/' || it == '\\' || Character.isISOControl(it) }

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        private fun encode(segment: String): String = buildString {
            for (c in segment) {
                if (c == '%' || c == '/' || c == '\t' || Character.isISOControl(c)) {
                    append('%').append("%02X".format(c.code and 0xFF).takeIf { c.code < 0x100 } ?: "3F")
                } else {
                    append(c)
                }
            }
        }

        private fun decode(segment: String): String? {
            val out = StringBuilder(segment.length)
            var i = 0
            while (i < segment.length) {
                val c = segment[i]
                if (c == '%') {
                    if (i + 2 >= segment.length) return null
                    val code = segment.substring(i + 1, i + 3).toIntOrNull(16) ?: return null
                    out.append(code.toChar())
                    i += 3
                } else {
                    out.append(c)
                    i++
                }
            }
            return out.toString()
        }
    }
}
