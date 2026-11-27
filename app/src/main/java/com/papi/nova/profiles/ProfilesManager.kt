package com.papi.nova.profiles

import android.content.Context
import android.content.SharedPreferences
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import androidx.annotation.NonNull
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.papi.nova.LimeLog
import java.io.File
import java.io.FileReader
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

class ProfilesManager private constructor() {
    private val profiles: MutableMap<UUID, SettingsProfile> = LinkedHashMap()
    private var activeProfileId: UUID? = null
    private val listeners: MutableList<ProfileChangeListener> = ArrayList()
    private var appContext: Context? = null
    internal var openProfileWriter: (File) -> FileOutputStream = { FileOutputStream(it) }
    enum class SaveResult { SAVED, SUPERSEDED, FAILED }
    private val snapshotLock = Any()
    private val persistenceLock=Any()
    private val persistenceRevision=java.util.concurrent.atomic.AtomicLong()
    private val persistenceExecutor=java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task,"NovaProfileWriter").apply { isDaemon=true }
    }

    fun load(context: Context?): Boolean {
        LimeLog.info("ArtemisProfile: Loading profile...")
        if (context == null) {
            return false
        }

        appContext = try {
            context.applicationContext
        } catch (e: Exception) {
            context
        }

        val safeContext = appContext ?: return false

        try {
            val dir = File(safeContext.filesDir, PROFILES_DIR)
            if (!dir.exists() && !dir.mkdirs()) {
                return false
            }
            val file = File(dir, PROFILES_FILE)
            if (!file.exists()) {
                return true
            }
            var migrated = false
            try {
                FileReader(file).use { reader ->
                    val type = object : TypeToken<ProfilesData>() {}.type
                    val data: ProfilesData? = Gson().fromJson(reader, type)
                    if (data?.profiles != null) {
                        profiles.clear()
                        for (profile in data.profiles.orEmpty()) {
                            migrated = profile.migrateStreamOptions() || migrated
                            profiles[profile.getUuid()] = profile
                        }
                        activeProfileId = data.activeProfileId
                    }
                }
                if (migrated && !save(safeContext)) return false
            } catch (e: IOException) {
                LimeLog.warning("ArtemisProfile: Failed to load profiles from file:$e")
                e.printStackTrace()
                return false
            }
        } catch (e: Exception) {
            LimeLog.warning("ArtemisProfile: Failed to load profiles:$e")
            e.printStackTrace()
            return false
        }

        return true
    }

    private fun snapshotForPersistence(candidate: SettingsProfile? = null): Pair<String, Long> = synchronized(snapshotLock) {
        val snapshotProfiles = LinkedHashMap(profiles)
        candidate?.let { snapshotProfiles[it.getUuid()] = it }
        val data=ProfilesData().apply {
            profiles=ArrayList(snapshotProfiles.values)
            activeProfileId=this@ProfilesManager.activeProfileId
        }
        Gson().toJson(data) to persistenceRevision.incrementAndGet()
    }

    private fun persistSnapshot(context: Context, snapshot: Pair<String, Long>): SaveResult = synchronized(persistenceLock) {
        val (json, revision) = snapshot
        if (revision != persistenceRevision.get()) return@synchronized SaveResult.SUPERSEDED
        try {
            val dir=File(context.filesDir,PROFILES_DIR)
            check(dir.exists() || dir.mkdirs())
            NovaProfileFile.write(File(dir,PROFILES_FILE), json, openProfileWriter)
            if (revision == persistenceRevision.get()) SaveResult.SAVED else SaveResult.SUPERSEDED
        } catch(error:Exception) {
            LimeLog.warning("Nova: Could not save profiles: ${error.message}")
            SaveResult.FAILED
        }
    }

    fun save(context: Context?): Boolean {
        if (context == null) return false
        return persistSnapshot(context, snapshotForPersistence()) == SaveResult.SAVED
    }

    /** Publish an editor draft only after its own snapshot saved without being superseded. */
    fun commit(context: Context, profile: SettingsProfile): Boolean {
        // The editor still owns its mutable draft while IO runs. Capture a detached
        // publication object, so later unsaved edits cannot become this write's receipt.
        val captured = Gson().fromJson(Gson().toJson(profile), SettingsProfile::class.java)
        val snapshot = snapshotForPersistence(captured)
        if (persistSnapshot(context, snapshot) != SaveResult.SAVED) return false
        val committed = synchronized(snapshotLock) {
            if (snapshot.second != persistenceRevision.get()) false
            else {
                profiles[captured.getUuid()] = captured
                true
            }
        }
        if (committed) notifyListeners()
        return committed
    }

    fun getProfiles(): MutableList<SettingsProfile> = ArrayList(profiles.values)

    fun add(profile: SettingsProfile) {
        profiles[profile.getUuid()] = profile
        notifyListeners()
        saveIfPossible()
    }

    fun update(profile: SettingsProfile) {
        profiles[profile.getUuid()] = profile
        notifyListeners()
        saveIfPossible()
    }

    /** Keep selection immediate; report this immutable snapshot's result on the writer thread. */
    fun updateDeferred(profile: SettingsProfile, onSaved: (SaveResult) -> Unit = {}) {
        val snapshot = synchronized(snapshotLock) {
            profiles[profile.getUuid()] = profile
            snapshotForPersistence()
        }
        notifyListeners()
        val context=appContext ?: run { onSaved(SaveResult.FAILED); return }
        // The snapshot lock is never held by disk IO. Revision checks under the IO lock
        // serialize writers and prevent an older queued snapshot from replacing a newer one.
        persistenceExecutor.execute {
            val result = persistSnapshot(context, snapshot)
            onSaved(result)
        }
    }

    internal fun awaitDeferredWritesForTest() = persistenceExecutor.submit {}.get(5,java.util.concurrent.TimeUnit.SECONDS)

    fun delete(uuid: UUID?) {
        profiles.remove(uuid)
        if (uuid == activeProfileId) {
            activeProfileId = null
        }
        notifyListeners()
        saveIfPossible()
    }

    fun setActive(uuid: UUID?) {
        activeProfileId = uuid
        notifyListeners()
        saveIfPossible()
    }

    fun getActive(): SettingsProfile? {
        return activeProfileId?.let { profiles[it] }
    }

    @NonNull
    fun getActiveName(): String {
        return getActive()?.getName() ?: ""
    }

    fun addListener(listener: ProfileChangeListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: ProfileChangeListener) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        for (listener in listeners) {
            listener.onProfilesChanged()
        }
    }

    fun getOverlayingSharedPreferences(context: Context): SharedPreferences =
        getOverlayingSharedPreferences(context, null)

    /** A saved profile by its UUID string, or null when it is malformed or no longer exists. */
    fun getProfile(uuid: String?): SettingsProfile? {
        val id = uuid?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return null
        return profiles[id]
    }

    /**
     * Settings for one launch that a network rule (or its one-launch override) chose: the named
     * saved profile overlays the base preferences exactly as the active one would, but the active
     * profile is not changed, so other hosts, resumes and the next launch are unaffected. A
     * missing profile falls back to the active overlay.
     */
    fun getOverlayingSharedPreferences(context: Context, launchProfileUuid: String?): SharedPreferences {
        val base = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val (profile, options) = launchOverlay(launchProfileUuid) ?: return base
        return OverlaySharedPreferences(base, options, profile === getProfile(launchProfileUuid))
    }

    /** The exact same overlay selects values and their descriptive source. No settings are changed. */
    private fun launchOverlay(launchProfileUuid: String?): Pair<SettingsProfile, Map<String, Any>>? {
        getProfile(launchProfileUuid)?.let { named -> named.getOptions()?.let { return named to it } }
        return getActive()?.let { active -> active.getOptions()?.let { active to it } }
    }

    fun profileSupplyingPreference(launchProfileUuid: String?, key: String): SettingsProfile? =
        launchOverlay(launchProfileUuid)?.takeIf { it.second.containsKey(key) }?.first

    private fun saveIfPossible(): Boolean {
        val context = appContext ?: return false
        return save(context)
    }

    private class ProfilesData {
        @JvmField
        var profiles: MutableList<SettingsProfile>? = null

        @JvmField
        var activeProfileId: UUID? = null
    }

    fun interface ProfileChangeListener {
        fun onProfilesChanged()
    }

    private class OverlaySharedPreferences(
        private val base: SharedPreferences,
        private val patch: Map<String, Any>,
        val oneLaunch: Boolean,
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> {
            val combined: MutableMap<String, Any?> = LinkedHashMap(base.all)
            combined.putAll(patch)
            return combined
        }

        override fun getString(key: String?, defValue: String?): String? {
            if (patch.containsKey(key)) return patch[key] as String?
            return base.getString(key, defValue)
        }

        override fun getInt(key: String?, defValue: Int): Int {
            if (patch.containsKey(key)) return (patch[key] as Number).toInt()
            return base.getInt(key, defValue)
        }

        override fun getLong(key: String?, defValue: Long): Long {
            if (patch.containsKey(key)) return (patch[key] as Number).toLong()
            return base.getLong(key, defValue)
        }

        override fun getFloat(key: String?, defValue: Float): Float {
            if (patch.containsKey(key)) return (patch[key] as Number).toFloat()
            return base.getFloat(key, defValue)
        }

        override fun getBoolean(key: String?, defValue: Boolean): Boolean {
            if (patch.containsKey(key)) return patch[key] as Boolean
            return base.getBoolean(key, defValue)
        }

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            if (patch.containsKey(key)) return patch[key] as MutableSet<String>?
            return base.getStringSet(key, defValues)
        }

        override fun contains(key: String?): Boolean {
            return patch.containsKey(key) || base.contains(key)
        }

        override fun edit(): SharedPreferences.Editor = base.edit()

        override fun registerOnSharedPreferenceChangeListener(listener: OnSharedPreferenceChangeListener?) {
            base.registerOnSharedPreferenceChangeListener(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(listener: OnSharedPreferenceChangeListener?) {
            base.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    companion object {
        /** Classic configuration reads can migrate keys. Keep these edits local to a one-launch read. */
        internal fun configurationRead(preferences: SharedPreferences): SharedPreferences =
            if (preferences is OverlaySharedPreferences && preferences.oneLaunch)
                com.papi.nova.EditProfileActivity.InMemorySharedPreferences(preferences.all)
            else preferences

        private const val PROFILES_DIR = "profiles"
        private const val PROFILES_FILE = "profiles.json"

        @JvmField
        var instance: ProfilesManager? = null

        @JvmStatic
        @Synchronized
        fun getInstance(): ProfilesManager {
            if (instance == null) {
                instance = ProfilesManager()
            }
            return instance!!
        }
    }
}
