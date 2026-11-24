package com.papi.nova.launcherexport

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.papi.nova.LimeLog
import com.papi.nova.api.PolarisApiClient
import com.papi.nova.shared.polaris.model.PolarisGame
import com.papi.nova.ui.NovaSpaceUiState
import java.io.ByteArrayOutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where the launcher export is, for Library Options' Launchers rows. */
sealed interface NovaLauncherExportUiState {
    data object Idle : NovaLauncherExportUiState

    data class Running(
        val target: NovaLauncherTarget,
        val completed: Int,
        val total: Int,
        val hostName: String,
        val cancelling: Boolean = false,
    ) : NovaLauncherExportUiState

    /** A run that wrote what it could; [NovaLauncherExportReport.problem] set when it stopped early. */
    data class Finished(
        val report: NovaLauncherExportReport,
        val folderLabel: String,
        /** Spaces and games without a stable identity, which no launcher can open. */
        val skipped: Int,
        val esDeLinked: Boolean,
    ) : NovaLauncherExportUiState

    /** Nothing was written: the reason, and the launcher to pick a folder for. */
    data class Stopped(val target: NovaLauncherTarget?, val reason: NovaLauncherExportStop) : NovaLauncherExportUiState
}

enum class NovaLauncherExportStop {
    ACCESS_LOST,
    MISSING,
    READ_ONLY,
    NAME_IN_USE,
    PROVIDER,
    NO_PICKER,
    NO_GAMES,
    HOST_UNKNOWN,

    /** A folder came back for a pick this screen could not place, so it was not used. */
    PICK_LOST;

    companion object {
        fun of(problem: NovaLauncherExportProblem): NovaLauncherExportStop = when (problem) {
            NovaLauncherExportProblem.ACCESS_LOST -> ACCESS_LOST
            NovaLauncherExportProblem.MISSING -> MISSING
            NovaLauncherExportProblem.READ_ONLY -> READ_ONLY
            NovaLauncherExportProblem.NAME_IN_USE -> NAME_IN_USE
            NovaLauncherExportProblem.PROVIDER -> PROVIDER
        }
    }
}

/** Which folder a picker result is for. */
enum class NovaLauncherFolderRole { ENTRIES, ES_DE }

/**
 * The launcher and folder the system picker was opened for. It lives in the screen's saved state,
 * so a result that arrives after Android stopped Nova behind the picker still finds its launcher,
 * and it is bound to the library's host, so it never applies to another PC's library. A result
 * with nothing to match is reported, never used.
 */
internal class NovaLauncherPendingPick(private val store: Store, hostUuid: String?) {
    /** Where the choice is kept: the screen's SavedStateHandle on a device. */
    interface Store {
        operator fun get(key: String): String?

        /** Null removes [key]. */
        operator fun set(key: String, value: String?)
    }

    private val host: String = hostUuid?.let(NovaLauncherEntry::normalizeUuid).orEmpty()

    fun begin(target: NovaLauncherTarget, role: NovaLauncherFolderRole) {
        store[KEY_HOST] = host
        store[KEY_TARGET] = target.id
        store[KEY_ROLE] = role.name
    }

    /** What the picker's result is for, once: null when no pick was open here, or it was another host's, or damaged. */
    fun take(): Pair<NovaLauncherTarget, NovaLauncherFolderRole>? {
        val savedHost = store[KEY_HOST]
        val target = NovaLauncherTarget.fromId(store[KEY_TARGET])
        val role = NovaLauncherFolderRole.entries.firstOrNull { it.name == store[KEY_ROLE] }
        clear()
        if (savedHost != host || target == null || role == null) return null
        return target to role
    }

    fun clear() {
        store[KEY_HOST] = null
        store[KEY_TARGET] = null
        store[KEY_ROLE] = null
    }

    internal companion object {
        const val KEY_HOST = "nova.launcher_export.pending.host"
        const val KEY_TARGET = "nova.launcher_export.pending.target"
        const val KEY_ROLE = "nova.launcher_export.pending.role"
    }
}

/**
 * Runs the export for the library's host, off the main thread and past a rotation, and remembers
 * the folders picked for each launcher with the access the user granted to them.
 */
class NovaLauncherExportViewModel internal constructor(
    context: Context,
    private val apiClient: PolarisApiClient,
    private val hostUuid: String?,
    private val hostName: String,
    savedState: SavedStateHandle,
) : ViewModel() {
    private val appContext = context.applicationContext
    private val resolver: ContentResolver = appContext.contentResolver
    private val prefs: SharedPreferences = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow<NovaLauncherExportUiState>(NovaLauncherExportUiState.Idle)
    val state: StateFlow<NovaLauncherExportUiState> = _state.asStateFlow()

    private var job: Job? = null
    private var exporter: NovaLauncherExporter? = null

    /** The launcher and folder the open picker is choosing for, past a rotation and past process death. */
    private val pendingPick = NovaLauncherPendingPick(
        object : NovaLauncherPendingPick.Store {
            override fun get(key: String): String? = savedState.get<String>(key)

            override fun set(key: String, value: String?) {
                if (value == null) savedState.remove<String>(key) else savedState[key] = value
            }
        },
        hostUuid,
    )

    fun beginPick(target: NovaLauncherTarget, role: NovaLauncherFolderRole) = pendingPick.begin(target, role)

    fun takePick(): Pair<NovaLauncherTarget, NovaLauncherFolderRole>? = pendingPick.take()

    fun abandonPick() = pendingPick.clear()

    val running: Boolean get() = job?.isActive == true

    /** The launcher exported to last, for Update games. */
    val lastTarget: NovaLauncherTarget? get() = NovaLauncherTarget.fromId(prefs.getString(KEY_LAST_TARGET, null))

    /** The folder remembered for [target] and [role], while Nova still has access to it. */
    fun folder(target: NovaLauncherTarget, role: NovaLauncherFolderRole): Uri? =
        prefs.getString(key(target, role), null)?.let(Uri::parse)?.takeIf(::hasAccess)

    /** Whether the last ES-DE export included its folder; Update games does the same. */
    private val lastUsedEsDeFolder: Boolean get() = prefs.getBoolean(KEY_ESDE_LINKED, false)

    /**
     * Keeps the access the picker granted to [uri] and remembers it for [target]'s [role]; the
     * folder it replaces gives its access back unless another launcher still uses it.
     */
    fun rememberFolder(target: NovaLauncherTarget, role: NovaLauncherFolderRole, uri: Uri): Boolean {
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (e: SecurityException) {
            LimeLog.warning("Nova: launcher folder access could not be kept: ${e.message}")
            return false
        }
        val key = key(target, role)
        val previous = prefs.getString(key, null)
        prefs.edit().putString(key, uri.toString()).apply()
        if (previous != null && previous != uri.toString() && prefs.all.none { (k, v) -> k != key && v == previous }) {
            runCatching {
                resolver.releasePersistableUriPermission(
                    Uri.parse(previous),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }
        return true
    }

    fun stop(target: NovaLauncherTarget?, reason: NovaLauncherExportStop) {
        if (!running) _state.value = NovaLauncherExportUiState.Stopped(target, reason)
    }

    /** Update games: the last launcher, its folders and the current library. */
    fun update(games: List<PolarisGame>): Boolean {
        val target = lastTarget ?: return false
        val esDe = if (target == NovaLauncherTarget.ES_DE && lastUsedEsDeFolder) folder(target, NovaLauncherFolderRole.ES_DE) else null
        return start(target, games, esDe)
    }

    /** Exports [games] for [target] into its remembered folder, with [esDe] for ES-DE's system. */
    fun start(target: NovaLauncherTarget, games: List<PolarisGame>, esDe: Uri?): Boolean {
        if (running) return false
        val host = hostUuid?.let(NovaLauncherEntry::normalizeUuid)
        if (host == null) {
            _state.value = NovaLauncherExportUiState.Stopped(target, NovaLauncherExportStop.HOST_UNKNOWN)
            return false
        }
        val entries = folder(target, NovaLauncherFolderRole.ENTRIES)
        if (entries == null) {
            _state.value = NovaLauncherExportUiState.Stopped(target, NovaLauncherExportStop.ACCESS_LOST)
            return false
        }
        val selection = exportable(games)
        if (selection.games.isEmpty()) {
            _state.value = NovaLauncherExportUiState.Stopped(target, NovaLauncherExportStop.NO_GAMES)
            return false
        }
        prefs.edit()
            .putString(KEY_LAST_TARGET, target.id)
            .putBoolean(KEY_ESDE_LINKED, target == NovaLauncherTarget.ES_DE && esDe != null)
            .apply()
        val byId = selection.source.associateBy { it.id.lowercase() }
        val exporter = NovaLauncherExporter(
            target = target,
            hostUuid = host,
            hostName = hostName,
            packageName = appContext.packageName,
            entries = NovaLauncherSafStore(resolver, entries),
            esDe = esDe?.let { NovaLauncherSafStore(resolver, it) },
            artwork = { game -> byId[game.appUuid]?.let { posterBytes(it) } },
        )
        this.exporter = exporter
        _state.value = NovaLauncherExportUiState.Running(target, 0, selection.games.size, hostName)
        job = viewModelScope.launch {
            val report = try {
                withContext(Dispatchers.IO) {
                    exporter.export(selection.games) { progress ->
                        // The exporter's own count: the one it actually works through.
                        _state.update { current ->
                            (current as? NovaLauncherExportUiState.Running)
                                ?.copy(completed = progress.completed, total = progress.total) ?: current
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A provider failing in a way nobody anticipated ends this run with a reason, not the app.
                LimeLog.warning("Nova: launcher export failed: ${e.javaClass.simpleName}")
                this@NovaLauncherExportViewModel.exporter = null
                _state.value = NovaLauncherExportUiState.Stopped(target, NovaLauncherExportStop.PROVIDER)
                return@launch
            }
            val wroteNothing = report.added + report.updated + report.unchanged == 0
            _state.value = if (report.problem != null && wroteNothing) {
                NovaLauncherExportUiState.Stopped(target, NovaLauncherExportStop.of(report.problem))
            } else {
                val label = withContext(Dispatchers.IO) { folderLabel(entries) }
                NovaLauncherExportUiState.Finished(report, label, selection.skipped, esDe != null)
            }
            this@NovaLauncherExportViewModel.exporter = null
        }
        return true
    }

    fun cancel() {
        val running = exporter ?: return
        running.cancel()
        _state.update { (it as? NovaLauncherExportUiState.Running)?.copy(cancelling = true) ?: it }
    }

    /** "ROMs/nova", as the user would find it in the launcher's folder picker. */
    private fun folderLabel(tree: Uri): String = try {
        val root = NovaLauncherSafStore(resolver, tree).root().name
        if (root.equals(NovaLauncherTarget.FOLDER_NAME, ignoreCase = true)) root else "$root/${NovaLauncherTarget.FOLDER_NAME}"
    } catch (e: Exception) {
        NovaLauncherTarget.FOLDER_NAME
    }

    private suspend fun posterBytes(game: PolarisGame): ByteArray? {
        if (PolarisApiClient.hostHasNoArtworkFor(game)) return null
        val bitmap = apiClient.loadExportPoster(game) ?: return null
        return ByteArrayOutputStream().use { out ->
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) out.toByteArray() else null
        }
    }

    private fun hasAccess(uri: Uri): Boolean = resolver.persistedUriPermissions.any {
        it.uri == uri && it.isReadPermission && it.isWritePermission
    }

    internal class Factory(
        context: Context,
        private val serverAddress: String,
        private val httpsPort: Int,
        serverCertDer: ByteArray?,
        private val hostUuid: String?,
        private val hostName: String,
    ) : ViewModelProvider.Factory {
        private val applicationContext = context.applicationContext
        private val serverCertificate = serverCertDer?.copyOf()

        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
            require(modelClass.isAssignableFrom(NovaLauncherExportViewModel::class.java))
            val client = PolarisApiClient(applicationContext, serverAddress, httpsPort, serverCertificate)
            // The library's saved state, so the open picker's launcher survives process death.
            return NovaLauncherExportViewModel(applicationContext, client, hostUuid, hostName, extras.createSavedStateHandle()) as T
        }
    }

    /** What the library holds that a launcher can open, and how many it cannot. */
    internal data class Selection(val games: List<NovaLauncherGame>, val source: List<PolarisGame>, val skipped: Int)

    companion object {
        private const val PREFS = "nova_launcher_export"
        private const val KEY_LAST_TARGET = "last_target"
        private const val KEY_ESDE_LINKED = "esde_linked"
        private const val JPEG_QUALITY = 90

        private fun key(target: NovaLauncherTarget, role: NovaLauncherFolderRole) =
            "folder.${target.id}.${role.name.lowercase()}"

        /**
         * The library's games a launcher can open: each has the host's app UUID that entries are
         * keyed by. A Space is a profile, not a game a file can name, and is left out.
         */
        internal fun exportable(games: List<PolarisGame>): Selection {
            val eligible = games.filter { !NovaSpaceUiState.isSpace(it) && NovaLauncherEntry.normalizeUuid(it.id) != null }
            // A host can list one app twice. It is one game and one entry, as the exporter counts
            // it, so progress ends where the export does; a repeat is not a game left out.
            val source = eligible.distinctBy { NovaLauncherEntry.normalizeUuid(it.id) }
            return Selection(
                games = source.map { NovaLauncherGame(it.id, it.appId, it.name) },
                source = source,
                skipped = games.size - eligible.size,
            )
        }
    }
}
