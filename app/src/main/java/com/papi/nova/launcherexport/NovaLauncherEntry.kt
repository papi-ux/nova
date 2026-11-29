package com.papi.nova.launcherexport

import java.text.Normalizer
import java.util.Locale
import java.util.UUID

/**
 * One game as a launcher sees it: a `.art` entry naming the paired host and the app, the same
 * format [com.papi.nova.utils.ShortcutHelper] has always exported and
 * [com.papi.nova.ShortcutTrampoline] opens. Comment lines start with `#`; every other line is
 * `[key] value`.
 *
 * Host and app names come from the host and are not trusted: every value is one line, and file
 * names are cut down to what FAT, exFAT and the launchers' own lists accept.
 *
 * The bulk export follows the launcher integrations in RamazanKara/nightjar at
 * 0659cd2e627e44c5861f287831456cf3ce2d71b9 (docs/FRONTENDS.md, FrontendEntry.java), GPL-3.0 as
 * Nova is. It is written afresh for Nova; no file was copied.
 */
object NovaLauncherEntry {
    const val EXTENSION = ".art"
    const val KEY_HOST_UUID = "host_uuid"
    const val KEY_HOST_NAME = "host_name"
    const val KEY_APP_UUID = "app_uuid"
    const val KEY_APP_NAME = "app_name"
    const val KEY_APP_ID = "app_id"

    /** An entry is a few hundred bytes; a file past this is not one. */
    const val MAX_BYTES = 16 * 1024
    private const val MAX_LINES = 64
    private const val MAX_VALUE_CHARS = 200

    /** The first line of every entry Nova writes. */
    const val HEADER = "# Nova launcher entry: opens this game in Nova on the paired host."

    private val LINE = Regex("""^\[([A-Za-z0-9_]{1,32})](?:[ \t]+(.*))?$""")
    private const val FAT_FORBIDDEN = "\\/:*?\"<>|"
    private val RESERVED_DOS_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    /** What an entry points at, normalised so two spellings of one UUID are the same key. */
    data class Identity(val hostUuid: String, val appUuid: String?, val appId: Int) {
        fun matches(hostUuid: String, game: NovaLauncherGame): Boolean =
            this.hostUuid == hostUuid &&
                if (appUuid != null) appUuid == game.appUuid else appId > 0 && appId == game.appId
    }

    sealed interface Parsed {
        data class Entry(val values: Map<String, String>) : Parsed {
            val identity: Identity? get() = identityOf(values)
        }
        data class Invalid(val reason: String) : Parsed
    }

    fun serialize(hostUuid: String, hostName: String, game: NovaLauncherGame): String = buildString {
        append(HEADER).append('\n')
        // The IDs come from the host too. A UUID is written as it was sent, so the single-game
        // export keeps a host's own spelling; anything that could start a line of its own cannot.
        line(KEY_HOST_UUID, singleLine(hostUuid))
        line(KEY_HOST_NAME, singleLine(hostName))
        line(KEY_APP_UUID, singleLine(game.appUuid))
        if (game.appId > 0) line(KEY_APP_ID, game.appId.toString())
        line(KEY_APP_NAME, singleLine(game.name))
    }

    private fun StringBuilder.line(key: String, value: String) {
        if (value.isNotEmpty()) append('[').append(key).append("] ").append(value).append('\n')
    }

    /**
     * Reads an entry strictly: an unknown file handed over by a launcher or found in the folder
     * never counts as one. Keys repeat at most once, values carry no control characters, and an
     * entry names a host.
     */
    fun parse(text: String): Parsed {
        if (text.length > MAX_BYTES) return Parsed.Invalid("too large")
        val body = text.removePrefix("\uFEFF")
        val lines = body.split('\n')
        if (lines.size > MAX_LINES) return Parsed.Invalid("too many lines")
        val values = LinkedHashMap<String, String>()
        lines.forEachIndexed { index, raw ->
            val line = raw.removeSuffix("\r").trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val match = LINE.matchEntire(line) ?: return Parsed.Invalid("line ${index + 1} is not [key] value")
            val key = match.groupValues[1].lowercase(Locale.ROOT)
            val value = match.groupValues[2].trim()
            if (value.any { Character.isISOControl(it) && it != '\t' }) {
                return Parsed.Invalid("line ${index + 1} has a control character")
            }
            if (key in values) return Parsed.Invalid("$key is repeated")
            if (value.isNotEmpty()) values[key] = value
        }
        if (KEY_HOST_UUID !in values && KEY_HOST_NAME !in values) return Parsed.Invalid("names no host")
        return Parsed.Entry(values)
    }

    fun identityOf(values: Map<String, String>): Identity? {
        val host = normalizeUuid(values[KEY_HOST_UUID]) ?: return null
        val appUuid = normalizeUuid(values[KEY_APP_UUID])
        val appId = values[KEY_APP_ID]?.toIntOrNull()?.takeIf { it > 0 } ?: 0
        if (appUuid == null && appId == 0) return null
        return Identity(host, appUuid, appId)
    }

    /** A canonical lower-case UUID, or null for anything that is not one. */
    fun normalizeUuid(value: String?): String? {
        val text = value?.trim() ?: return null
        if (text.length != 36) return null
        return try {
            UUID.fromString(text).toString().takeIf { it.equals(text, ignoreCase = true) }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * One line of plain text: control, line and paragraph separators, bidirectional overrides and
     * byte-order marks become spaces, runs of space become one, and the result is at most
     * [MAX_VALUE_CHARS] characters without splitting a surrogate pair.
     */
    fun singleLine(value: String): String {
        val normalized = Normalizer.normalize(value, Normalizer.Form.NFC)
        val out = StringBuilder(normalized.length)
        var lastSpace = true
        for (c in normalized) {
            val space = Character.isISOControl(c) || Character.isWhitespace(c) || c.isFormatControl()
            if (space) {
                if (!lastSpace) out.append(' ')
                lastSpace = true
            } else {
                out.append(c)
                lastSpace = false
            }
        }
        return out.toString().trim().truncateChars(MAX_VALUE_CHARS)
    }

    private fun Char.isFormatControl(): Boolean =
        this == ' ' || this == ' ' || this == '\uFEFF' || this == '‎' || this == '‏' ||
            this in '‪'..'‮' || this in '⁦'..'⁩'

    /**
     * A file name for [name] without its extension that FAT/exFAT cards and the launchers' lists
     * accept: no path separators or reserved characters, no leading dot that hides it, no trailing
     * dot or space that FAT drops, no DOS device name, and short enough to leave room for a
     * disambiguating suffix and the extension within the 255-byte limit.
     */
    fun fileBaseName(name: String, maxChars: Int = 100, maxBytes: Int = 160): String {
        val cleaned = singleLine(name).map { if (it in FAT_FORBIDDEN) ' ' else it }.joinToString("")
        var base = cleaned.replace(Regex("\\s+"), " ").trim()
            .replace(Regex("^[.\\s]+"), "")
        base = truncate(base, maxChars, maxBytes).replace(Regex("[.\\s]+$"), "")
        // A device name is reserved whatever follows its first dot, so the mark goes on the name
        // itself: "CON.Game" becomes "CON_.Game", not "CON.Game_".
        val stem = base.substringBefore('.').trimEnd()
        if (stem.uppercase(Locale.ROOT) in RESERVED_DOS_NAMES) base = stem + "_" + base.substring(stem.length)
        return base.ifEmpty { "Game" }
    }

    private fun truncate(text: String, maxChars: Int, maxBytes: Int): String {
        var end = 0
        var bytes = 0
        while (end < text.length) {
            val codePoint = text.codePointAt(end)
            val chars = Character.charCount(codePoint)
            val encoded = when {
                codePoint < 0x80 -> 1
                codePoint < 0x800 -> 2
                codePoint < 0x10000 -> 3
                else -> 4
            }
            if (end + chars > maxChars || bytes + encoded > maxBytes) break
            end += chars
            bytes += encoded
        }
        return text.substring(0, end)
    }

    private fun String.truncateChars(max: Int): String = truncate(this, max, Int.MAX_VALUE)

    /**
     * File names to try for [game], in order: its own name, then with the host's name, then
     * numbered. The first that is free, or already this game's, is the one it keeps.
     */
    fun candidateBaseNames(game: NovaLauncherGame, hostName: String): Sequence<String> = sequence {
        val base = fileBaseName(game.name)
        yield(base)
        val host = fileBaseName(hostName, maxChars = 40, maxBytes = 60).takeIf { hostName.isNotBlank() } ?: "PC"
        val hosted = "$base ($host)"
        yield(hosted)
        for (n in 2..99) yield("$hosted ($n)")
    }
}

/** A game the export writes: the stable identity the host gives it, and the name it shows. */
data class NovaLauncherGame(val appUuid: String, val appId: Int, val name: String)
