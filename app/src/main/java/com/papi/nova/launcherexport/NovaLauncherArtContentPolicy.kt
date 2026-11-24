package com.papi.nova.launcherexport

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale

/**
 * When [com.papi.nova.ShortcutTrampoline] may read a `.art` entry a launcher hands it as a
 * `content://` URI. ES-DE, Beacon and Daijisho pass entries that way, with a read grant; Nova
 * holds no storage permission to read them any other way.
 *
 * Reading one adds no launch authority: the trampoline already accepts the same host and app as
 * extras from any app, and the host must still be one this device paired with. What it must not
 * become is a way to make Nova read its own private data, or something nobody granted it:
 * - the authority is a plain one (no `user@` prefix), and none of Nova's own;
 * - it resolves to an installed provider, and that provider is not Nova's;
 * - the platform holds a read grant on this URI for Nova, not merely an Intent flag. Any grant
 *   Nova holds counts: the launcher's, or one Nova already has, such as the folder it exports to;
 * - its path or display name ends in `.art`.
 * Then at most [NovaLauncherEntry.MAX_BYTES] are read, as strict UTF-8, and parsed strictly.
 */
object NovaLauncherArtContentPolicy {
    enum class Refusal {
        NOT_CONTENT,
        BAD_AUTHORITY,
        OWN_PROVIDER,
        UNRESOLVED_PROVIDER,
        NOT_GRANTED,
        NOT_ART,
        UNREADABLE,
        TOO_LARGE,
        NOT_AN_ENTRY,
    }

    /** What the platform says about a URI, gathered by the caller. */
    data class Facts(
        val scheme: String?,
        val authority: String?,
        val path: String?,
        /** The installed package serving [authority], or null when none resolves. */
        val providerPackage: String?,
        /** Whether the platform holds a read grant on this URI for Nova. */
        val granted: Boolean,
        /** The provider's display name for it, when the path alone does not end in `.art`. */
        val displayName: String? = null,
    )

    private val AUTHORITY = Regex("^[A-Za-z0-9_][A-Za-z0-9._-]*$")

    /** Null when the URI may be read. */
    fun check(facts: Facts, ownPackage: String, ownAuthorities: Set<String>): Refusal? {
        if (facts.scheme != "content") return Refusal.NOT_CONTENT
        val authority = facts.authority
        if (authority == null || !AUTHORITY.matches(authority)) return Refusal.BAD_AUTHORITY
        if (authority in ownAuthorities) return Refusal.OWN_PROVIDER
        if (facts.providerPackage == ownPackage) return Refusal.OWN_PROVIDER
        // Asked before the provider must resolve: Android hides another app's provider from Nova
        // until that app grants Nova access, so an ungranted entry would only look unknown.
        if (!facts.granted) return Refusal.NOT_GRANTED
        if (facts.providerPackage == null) return Refusal.UNRESOLVED_PROVIDER
        if (!namesArt(facts.path) && !namesArt(facts.displayName)) return Refusal.NOT_ART
        return null
    }

    fun namesArt(name: String?): Boolean =
        name != null && name.lowercase(Locale.ROOT).endsWith(NovaLauncherEntry.EXTENSION)

    /**
     * Reads at most [maxBytes] from [input], calling [checkActive] between reads so a cancelled
     * read stops; null when there is more than that. The caller closes [input].
     */
    @Throws(IOException::class)
    fun readBounded(input: InputStream, maxBytes: Int, checkActive: () -> Unit = {}): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            checkActive()
            val count = input.read(buffer)
            if (count < 0) return out.toByteArray()
            if (out.size() + count > maxBytes) return null
            out.write(buffer, 0, count)
        }
    }

    /** An entry's values from its bytes, or why they are not one. */
    sealed interface Read {
        data class Entry(val values: Map<String, String>) : Read
        data class Refused(val refusal: Refusal) : Read
    }

    fun parse(bytes: ByteArray?): Read {
        bytes ?: return Read.Refused(Refusal.TOO_LARGE)
        val text = NovaLauncherExporter.decodeUtf8(bytes) ?: return Read.Refused(Refusal.NOT_AN_ENTRY)
        return when (val parsed = NovaLauncherEntry.parse(text)) {
            is NovaLauncherEntry.Parsed.Entry -> Read.Entry(parsed.values)
            is NovaLauncherEntry.Parsed.Invalid -> Read.Refused(Refusal.NOT_AN_ENTRY)
        }
    }
}
