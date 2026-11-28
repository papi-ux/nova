package com.papi.nova.nvstream

import android.content.Context
import android.content.Intent
import com.papi.nova.Game
import com.papi.nova.hosts.NovaHostCapabilityCache
import com.papi.nova.manager.WorkerLaunchContract
import com.papi.nova.preferences.PreferenceConfiguration.FormatOption
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.cert.X509Certificate

/** Local evidence of the range the host accepted. Only equality fingerprints survive process death. */
internal class PyroWaveSdrSessions(context: Context) {
    private val records = context.getSharedPreferences("nova_pyrowave_sdr_sessions", Context.MODE_PRIVATE)

    private fun fingerprint(vararg fields: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (field in fields) {
            val bytes = field.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun owner(host: X509Certificate?, client: String?): String? =
        NovaHostCapabilityCache.fingerprint(host)?.takeIf { !client.isNullOrBlank() }?.let { fingerprint(it, client.orEmpty()) }

    private fun session(owner: String, appId: Int, uuid: String?, token: String?): String? =
        token?.takeIf { it.isNotBlank() && appId > 0 }?.let { fingerprint(owner, appId.toString(), uuid.orEmpty(), it) }

    fun accepted(host: X509Certificate?, client: String, appId: Int, uuid: String?, token: String?) {
        val owner = owner(host, client) ?: return
        val session = session(owner, appId, uuid, token) ?: return
        // Called on the connection thread after /launch succeeds, before a disconnect can replace Game.
        synchronized(lock) { records.edit().putString(owner, session).commit() }
    }

    fun appliesToResume(intent: Intent, host: X509Certificate?, format: FormatOption?): Boolean {
        val id = intent.getIntExtra(Game.EXTRA_APP_ID, 0)
        val uuid = intent.getStringExtra(Game.EXTRA_APP_UUID)
        if (format != FormatOption.FORCE_PYROWAVE || !intent.getBooleanExtra(Game.EXTRA_RESUME_EXISTING, false) ||
            !intent.getBooleanExtra(Game.EXTRA_EXPECTED_SESSION_OWNED, false) || intent.getBooleanExtra(Game.EXTRA_WATCH_ONLY, false) ||
            WorkerLaunchContract.isProfileApp(uuid ?: id.toString())) return false
        return matches(host, intent.getStringExtra(Game.EXTRA_UNIQUEID), id, uuid, intent.getStringExtra(Game.EXTRA_EXPECTED_SESSION_TOKEN))
    }

    fun matches(host: X509Certificate?, client: String?, id: Int, uuid: String?, token: String?): Boolean {
        val owner = owner(host, client) ?: return false
        val candidate = session(owner, id, uuid, token) ?: return false
        return records.getString(owner, null) == candidate
    }

    /** A paired serverinfo that no longer names this owner's game retires its old range. */
    fun observe(host: X509Certificate?, client: String, appId: Int, uuid: String?, token: String?, owned: Boolean?) {
        val owner = owner(host, client) ?: return
        synchronized(lock) {
            val saved = records.getString(owner, null) ?: return
            if (owned != true || saved != session(owner, appId, uuid, token)) records.edit().remove(owner).apply()
        }
    }

    fun ended(host: X509Certificate?, client: String, appId: Int, uuid: String?, token: String?) {
        val owner = owner(host, client) ?: return
        val ended = session(owner, appId, uuid, token) ?: return
        synchronized(lock) {
            if (records.getString(owner, null) == ended) records.edit().remove(owner).apply()
        }
    }

    private companion object { val lock = Any() }
}
