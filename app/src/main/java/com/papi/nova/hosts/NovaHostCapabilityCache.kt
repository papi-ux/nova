package com.papi.nova.hosts

import android.content.Context
import android.content.SharedPreferences
import com.papi.nova.nvstream.http.ComputerDetails
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest
import java.security.cert.CertificateEncodingException
import java.security.cert.X509Certificate

/**
 * The last capabilities each paired host reported, so its menu can still explain itself while it
 * is offline (#348). An entry belongs to one host ID and the certificate Nova pinned when pairing:
 * a different certificate, an unpaired reply or a damaged entry discards it. Only the evidence is
 * stored, with no address, MAC or name.
 *
 * What it returns is description only. Nothing reads this cache to allow or refuse a launch,
 * stream or input; those keep asking the host at the time.
 */
class NovaHostCapabilityCache(
    private val prefs: SharedPreferences,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE))

    /**
     * Remembers what an online, paired host reported in [details]. A poll repeats the same reply,
     * so an unchanged entry is rewritten only once [REFRESH_MILLIS] have passed, which keeps its
     * Last reported time honest without writing every poll. A host that now says this device is
     * not paired drops its entry.
     */
    fun record(details: ComputerDetails) {
        val evidence = details.hostEvidence ?: return
        if (details.state != ComputerDetails.State.ONLINE || details.uuid.isBlank()) return
        if (!evidence.paired) {
            forget(details.uuid)
            return
        }
        val fingerprint = fingerprint(details.serverCert) ?: return
        val now = clock()
        val stored = decode(prefs.getString(details.uuid, null))
        if (stored != null && stored.fingerprint == fingerprint && stored.evidence == evidence &&
            now >= stored.observedAtMillis && now - stored.observedAtMillis < REFRESH_MILLIS
        ) {
            return
        }
        prefs.edit().putString(details.uuid, encode(fingerprint, now, evidence)).apply()
    }

    /**
     * What [details]'s host reported most recently: this poll's reply while it is online and sent
     * one, otherwise the recorded reply for the same host and pinned certificate, or null.
     */
    fun snapshotFor(details: ComputerDetails): NovaHostCapabilitySnapshot? {
        val live = details.hostEvidence
        if (live != null && details.state == ComputerDetails.State.ONLINE) {
            return NovaHostCapabilitySnapshot(live, fresh = true, observedAtMillis = clock())
        }
        return recorded(details)
    }

    /** The recorded reply for [details]'s host and pinned certificate, never fresh. */
    fun recorded(details: ComputerDetails): NovaHostCapabilitySnapshot? {
        if (details.uuid.isBlank()) return null
        val fingerprint = fingerprint(details.serverCert) ?: return null
        val raw = prefs.getString(details.uuid, null) ?: return null
        val stored = decode(raw)
        if (stored == null || stored.fingerprint != fingerprint || !stored.evidence.paired ||
            stored.observedAtMillis > clock() + MAX_CLOCK_SKEW_MILLIS
        ) {
            // Damaged, from another pairing, or dated in the future: it describes nothing here.
            forget(details.uuid)
            return null
        }
        return NovaHostCapabilitySnapshot(stored.evidence, fresh = false, observedAtMillis = stored.observedAtMillis)
    }

    fun forget(uuid: String) {
        if (uuid.isNotBlank() && prefs.contains(uuid)) prefs.edit().remove(uuid).apply()
    }

    private class Stored(val fingerprint: String, val observedAtMillis: Long, val evidence: NovaHostEvidence)

    private fun encode(fingerprint: String, observedAtMillis: Long, evidence: NovaHostEvidence): String =
        JSONObject()
            .put("v", FORMAT_VERSION)
            .put("cert", fingerprint)
            .put("at", observedAtMillis)
            .put("evidence", evidence.toJson())
            .toString()

    private fun decode(raw: String?): Stored? {
        if (raw == null) return null
        return try {
            val json = JSONObject(raw)
            if (json.optInt("v", -1) != FORMAT_VERSION) return null
            val fingerprint = json.getString("cert").takeIf { FINGERPRINT.matches(it) } ?: return null
            val observedAt = json.getLong("at").takeIf { it > 0 } ?: return null
            val evidence = NovaHostEvidence.fromJson(json.optJSONObject("evidence")) ?: return null
            Stored(fingerprint, observedAt, evidence)
        } catch (_: JSONException) {
            null
        }
    }

    companion object {
        const val PREFERENCES = "nova_host_capabilities"
        const val FORMAT_VERSION = 1

        /** How long an unchanged reply goes before its entry is rewritten with a new time. */
        const val REFRESH_MILLIS = 10 * 60 * 1000L

        /** A recorded time further ahead of this device's clock than this is treated as damage. */
        const val MAX_CLOCK_SKEW_MILLIS = 24 * 60 * 60 * 1000L

        private val FINGERPRINT = Regex("[0-9a-f]{64}")

        /** SHA-256 of the pinned certificate, or null without one. */
        internal fun fingerprint(cert: X509Certificate?): String? {
            val encoded = try {
                cert?.encoded
            } catch (_: CertificateEncodingException) {
                null
            } ?: return null
            if (encoded.isEmpty()) return null
            return MessageDigest.getInstance("SHA-256").digest(encoded).joinToString("") { "%02x".format(it) }
        }
    }
}
