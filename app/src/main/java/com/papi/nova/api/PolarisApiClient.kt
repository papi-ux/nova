package com.papi.nova.api

import com.papi.nova.shared.polaris.contract.PolarisV1
import android.graphics.Bitmap
import android.content.Context
import com.papi.nova.binding.PlatformBinding
import com.papi.nova.binding.video.PerfOverlaySample
import android.widget.ImageView
import com.papi.nova.LimeLog
import com.papi.nova.R
import com.papi.nova.shared.polaris.model.PolarisGame
import com.papi.nova.nvstream.http.LimelightCryptoProvider
import com.papi.nova.nvstream.http.NvHTTP
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Protocol
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.ByteArrayInputStream
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.Proxy
import java.net.URI
import java.net.URLDecoder
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager
import androidx.collection.LruCache

/** What the host said when a client asked it to sleep. */
data class PolarisHostSleepResult(
    val accepted: Boolean,
    val code: String = "",
    val message: String = "",
)

data class PolarisApiRejection(
    val httpStatus: Int,
    val code: String,
    val error: String,
)

/** Binds an output reading to the connected GameStream launch and its paired status read. */
class DisplayPreviewSession private constructor(
    val appSessionId: String, val generation: Long, private val token: String, private val watch: Boolean
) {
    internal fun matches(status: PolarisSessionStatus?): Boolean =
        status != null && matchesReceiver(status, token, watch) && status.appSessionId == appSessionId && status.sessionGeneration == generation

    companion object {
        private fun matchesReceiver(status: PolarisSessionStatus?, token: String?, watch: Boolean): Boolean =
            status != null && status.authorityContractValid && status.streamingActive && !status.shutdownRequested &&
                !token.isNullOrBlank() && status.sessionToken == token && status.appSessionId.isNotBlank() && status.sessionGeneration > 0 &&
                (if (watch) status.isViewer && !status.ownedByClient else status.clientRole == "owner" && status.ownedByClient)

        internal fun capture(status: PolarisSessionStatus?, token: String?, watch: Boolean): DisplayPreviewSession? {
            if (status == null || token == null || !matchesReceiver(status, token, watch)) return null
            return DisplayPreviewSession(status.appSessionId, status.sessionGeneration, token, watch)
        }
    }
}

class PolarisApiRejectedException(
    val rejection: PolarisApiRejection,
) : IOException(rejection.error)

data class PolarisArtworkMatchCandidate(
    val provider: String,
    val providerGameId: String,
    val title: String,
    val steamAppid: String? = null,
    val releaseYear: Int? = null,
    val confidence: Double = 0.0,
    val posterPreviewUrl: String? = null,
)

data class PolarisArtworkChoice(
    val kind: String,
    val selectionToken: String,
    val previewUrl: String,
    val expiresAt: Long,
)

enum class PolarisArtworkUpdateStatus {
    HEALTHY,
    UPDATED,
    CUSTOM_PRESERVED,
    PARTIAL_FAILURE,
}

data class PolarisArtworkUpdateResult(
    val manifest: PolarisGame.ArtworkManifest,
    val status: PolarisArtworkUpdateStatus,
    val requestedKinds: List<String>,
    val remainingKinds: List<String>,
)

/**
 * Polaris refused an artwork search and said why. [code] is the host's stable
 * failure word (for example `steamgriddb_unauthorized`); an older host that sent
 * no body leaves it null.
 */
class PolarisArtworkSearchUnavailableException(
    val code: String?,
    val httpStatus: Int,
) : IOException("artwork candidate search HTTP $httpStatus${code?.let { " ($it)" } ?: ""}")

class PolarisArtworkLibraryUpdateUnavailableException :
    IOException("Polaris artwork library update API unavailable")

enum class PolarisLaunchHostKind {
    CURRENT_POLARIS,
    LEGACY_POLARIS,
    NON_POLARIS,
    UNKNOWN
}

/**
 * Host family read from GameStream serverinfo's <state> field, the one signal
 * every reachable GameStream host reports the same way. POLARIS_SERVER_* is
 * Polaris; SUNSHINE_SERVER_*, MJOLNIR (GeForce Experience) and every other
 * value is a stock host; absent or unreadable is ambiguous.
 */
enum class PolarisServerFamily {
    POLARIS,
    STOCK,
    UNKNOWN
}

/**
 * HTTP client for Polaris REST API on the nvhttp port (47984).
 * Uses the same client certificate as Moonlight pairing.
 */
class PolarisApiClient @JvmOverloads constructor(
    context: Context,
    private val serverAddress: String,
    private val httpsPort: Int = 47984,
	private val pinnedServerCert: X509Certificate? = null
) {

    constructor(context: Context, serverAddress: String, httpsPort: Int, serverCertDer: ByteArray?) :
        this(context, serverAddress, httpsPort, decodeCertificate(serverCertDer))

    @JvmField val client: OkHttpClient
    private var apiKeyManager: X509KeyManager? = null
    private var apiTrustManager: X509TrustManager? = null
    private val resolvedHttpsPort = if (httpsPort > 0) httpsPort else 47984
    private val baseUrl = "https://$serverAddress:$resolvedHttpsPort/polaris/v1"
    private val webBaseUrl = "https://$serverAddress:${resolvedHttpsPort + 6}"
    @Volatile private var advertisedEventsPort: Int? = null
    val sessionEventsUrl: String? get() = advertisedEventsPort?.let { port ->
        okhttp3.HttpUrl.Builder().scheme("https").host(serverAddress.removeSurrounding("[", "]"))
            .port(port).addPathSegments("api/polaris/events").build().toString()
    }
    // Read the immutable snapshot before invoking UI code; never hold the API monitor through a consumer.
    fun <T> withCurrentSessionStatus(consumer: (PolarisSessionStatus?) -> T): T = consumer(mutableSessionStatus.value)
    @Synchronized fun invalidateLiveTuningEvent() {
        val current = mutableSessionStatus.value ?: return
        if (current.liveTuningPresent) publishStatus(current.copy(liveTuning = null, liveTuningPresent = true, liveTuningUnavailable = false))
    }
    @Synchronized fun acceptLiveTuningEvent(live: LiveTuningStatus) {
        val current = mutableSessionStatus.value ?: return
        if (current.liveTuning?.hostInstance == live.hostInstance &&
            current.sessionGeneration == live.sessionGeneration && current.appSessionId == live.appSessionId) {
            publishStatus(current.copy(liveTuning = live, liveTuningPresent = true, liveTuningUnavailable = false))
        }
    }
    // Status reads are authoritative resync boundaries. Serializing their I/O
    // prevents a delayed, previously unseen old host from replacing a new one.
    private val statusObservationLock = Any()
    private val liveTuningReducer = LiveTuningReducer()
    private val mutableSessionStatus = kotlinx.coroutines.flow.MutableStateFlow<PolarisSessionStatus?>(null)
    val sessionStatusUpdates: kotlinx.coroutines.flow.StateFlow<PolarisSessionStatus?> = mutableSessionStatus
    private val frameSubmissionScope = com.papi.nova.binding.video.FrameSubmissionScopeTracker()
    internal fun frameSubmissionStatus() = frameSubmissionScope.current()
    private data class CommandKeySession(val id: String, val generation: Long) {
        fun matches(status: PolarisSessionStatus) = id.isNotBlank() &&
            id == status.appSessionId && generation == status.sessionGeneration
    }
    private var commandKeySession: CommandKeySession? = null
    @Volatile private var commandKeysRestricted = false
    /** A failed reading removes telemetry, but cannot grant input after a viewer/denied reading. */
    val commandKeysAllowed: Boolean get() = !commandKeysRestricted

    // A client can observe the previous owned session before its new stream launches. Only an
    // actual denial binds a session; another session's owner cannot clear that standing denial.
    private fun updateCommandKeyAuthority(status: PolarisSessionStatus) {
        val session = commandKeySession
        val owner = status.authorityContractValid && status.isStreaming &&
            status.clientRole == "owner" && status.ownedByClient
        if (status.isViewer || (status.authorityContractValid && status.isStreaming && !status.ownedByClient)) {
            if (session == null) commandKeySession = CommandKeySession(status.appSessionId, status.sessionGeneration)
            commandKeysRestricted = true
        } else if (owner && commandKeysRestricted && session?.matches(status) == true) {
            // Retire the recovered denial so a later legitimate owner launch is not pinned here.
            // An identityless denial never matches and cannot be cleared by guessing.
            commandKeySession = null
            commandKeysRestricted = false
        }
    }

    internal val doctorAiReadings = DoctorAiReadings()
    private fun observeDoctorAi(status: PolarisSessionStatus?, freshRead: Boolean) {
        doctorAiReadings.observe(DoctorAiReading(
            supported = latestCapabilities?.features?.doctorAiExplanationV1 == true,
            descriptor = status?.doctorAiExplanationRequest,
            scope = status?.doctorAiScope(),
            observedAtMs = if (status == null) 0 else if (freshRead) System.nanoTime() / 1_000_000
                else doctorAiReadings.current.observedAtMs,
        ))
    }

    internal fun retireDoctorAiRequests() {
        doctorAiReadings.observe(DoctorAiReading(supported = latestCapabilities?.features?.doctorAiExplanationV1 == true))
    }

    // Keep the existing one-argument publication seam and legacy reducer behavior.
    @Synchronized private fun publishStatus(status: PolarisSessionStatus?): PolarisSessionStatus? =
        publishStatusObservation(status, false)

    @Synchronized private fun publishStatusObservation(status: PolarisSessionStatus?, freshRead: Boolean): PolarisSessionStatus? {
        if (status == null) { frameSubmissionScope.observe(null); mutableSessionStatus.value = null; observeDoctorAi(null, false); return null }
        if (status.liveTuning != null && liveTuningReducer.accept(status.liveTuning) == null) {
            frameSubmissionScope.invalidateIfDifferent(status)
            val previous = doctorAiReadings.current
            if (status.doctorAiScope() != previous.scope || status.doctorAiExplanationRequest?.enabled != true ||
                status.doctorAiExplanationRequest.permitted != true) retireDoctorAiRequests()
            return mutableSessionStatus.value
        }
        updateCommandKeyAuthority(status)
        frameSubmissionScope.observe(status)
        mutableSessionStatus.value = status
        observeDoctorAi(status, freshRead)
        return status
    }
    private val artworkDiskCache = PolarisArtworkDiskCache(context.applicationContext, serverAddress, resolvedHttpsPort)
    private val artworkResolveOnce = ArtworkResolveOnce<PolarisGame.ArtworkManifest>()
    private val imageScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(3))
    private val coverCache = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    companion object {
        /** Retire a disposed artwork view without canceling another view's request or cache. */
        fun releaseArtworkView(view: ImageView) {
            val job = view.getTag(R.id.nova_artwork_job) as? Job
            // Invalidate completion checks before cancellation can deliver a callback.
            view.setTag(R.id.nova_artwork_request_key, null)
            view.setTag(R.id.nova_artwork_job, null)
            view.setImageDrawable(null)
            job?.cancel()
        }

        const val WEB_UI_HTTPS_PORT = 47990
        /**
         * How long a stop with no answer is checked against session status before Nova says how
         * it went (#487): the host was idle 0.44 s after Nova's 10 s timeout on the RP6.
         */
        internal const val STOP_CONFIRM_WITHIN_MS = 5_000L
        /** The pause between status reads while that check finds the session still there. */
        private const val STOP_CONFIRM_POLL_MS = 250L
        private const val SERVERINFO_IDENTITY_TIMEOUT_SECONDS = 3L
        // GameStream serves HTTP five ports above its HTTPS port (47989 vs 47984).
        private const val GAMESTREAM_HTTP_HTTPS_PORT_OFFSET = 5
        private const val CLIENT_CERT_ALIAS = "Limelight-RSA"
        // Poster-shaped bucket; also the fallback for studio preview cells.
        private const val PREVIEW_TARGET_WIDTH = 512
        private const val PREVIEW_TARGET_HEIGHT = 768

        @JvmStatic
        fun decodeCertificate(serverCertDer: ByteArray?): X509Certificate? {
            if (serverCertDer == null) return null
            return CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(serverCertDer)) as X509Certificate
        }

        @JvmStatic
        internal fun buildArtworkHttpClient(base: OkHttpClient): OkHttpClient =
            base.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .callTimeout(ARTWORK_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(ARTWORK_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()

        @JvmStatic
        internal suspend fun awaitArtworkResponse(call: Call): Response =
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(
                    object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(e)
                            }
                        }

                        override fun onResponse(call: Call, response: Response) {
                            if (continuation.isActive) {
                                continuation.resume(response) { _, value, _ -> value.close() }
                            } else {
                                response.close()
                            }
                        }
                    },
                )
            }

        @JvmStatic
        internal fun buildNonRetryableHttpClient(base: OkHttpClient): OkHttpClient =
            base.newBuilder()
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()

        // TLS session resumption against a server that intermittently rejects it (e.g. a
        // missing server-side session id context) surfaces as an SSLException on an
        // otherwise-healthy link; one fresh-handshake retry is the correct recovery. Only
        // idempotent requests may ride this helper.
        @JvmStatic
        internal fun <T> runWithTransientTlsRetry(
            onTransient: () -> Unit,
            retryDelayMs: Long = 150L,
            attempt: () -> T
        ): T {
            return try {
                attempt()
            } catch (e: SSLException) {
                LimeLog.warning("Nova: retrying once after transient TLS failure: ${e.javaClass.simpleName}: ${e.message}")
                onTransient()
                if (retryDelayMs > 0) {
                    Thread.sleep(retryDelayMs)
                }
                attempt()
            }
        }

        @JvmStatic
        internal fun parseArtworkJsonBytes(bytes: ByteArray): JSONObject? {
            val text = bytes.toString(Charsets.UTF_8)
            if (text.isBlank()) return null
            return try {
                JSONObject(text)
            } catch (_: JSONException) {
                throw IOException("invalid artwork JSON")
            }
        }

        private val SAFE_GAME_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,255}")
        private val CANDIDATE_PREVIEW_PATH = Regex(
            "^/polaris/v1/games/[A-Za-z0-9][A-Za-z0-9._-]{0,255}/artwork/candidate/[0-9a-f]{32}/(poster|hero|logo|icon)$",
        )
        private val OPAQUE_SELECTION_TOKEN = Regex("[0-9a-f]{32}")
        private val PROVIDER_GAME_ID = Regex("[1-9][0-9]{0,19}")
        private val STEAM_APP_ID = Regex("[1-9][0-9]{0,9}")
        private val ARTWORK_KINDS = listOf("poster", "hero", "logo", "icon")
        // Polaris' legacy cover endpoint can return its bundled box.png with HTTP 200.
        // Only those exact bytes stand in for missing artwork.
        private val stockLegacyBoxDigest = "d9164ebd069b5f735eb8efc557801778498da37f572ef70e3d35604739e6c613"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        private fun isStockLegacyBox(bytes: ByteArray): Boolean =
            bytes.size == 680 && java.security.MessageDigest.getInstance("SHA-256").digest(bytes).contentEquals(stockLegacyBoxDigest)

        private const val MAX_ARTWORK_JSON_BYTES = 1024 * 1024
        private const val ARTWORK_REQUEST_TIMEOUT_SECONDS = 120L

        @JvmStatic
        internal fun paginateAllGames(
            pageSize: Int,
            fetchPage: (offset: Int) -> List<PolarisGame>,
        ): List<PolarisGame> {
            require(pageSize > 0)
            val games = linkedMapOf<String, PolarisGame>()
            var offset = 0
            while (true) {
                val before = games.size
                val batch = fetchPage(offset)
                batch.forEach { game ->
                    if (!games.containsKey(game.id)) {
                        games[game.id] = game
                    }
                }
                if (batch.size < pageSize) return games.values.toList()
                if (games.size == before) {
                    throw IOException("game library pagination made no progress")
                }
                if (offset > Int.MAX_VALUE - pageSize) {
                    throw IOException("game library pagination overflow")
                }
                offset += pageSize
            }
        }

        private fun sanitizedCandidateTitle(value: String): String? {
            val title = value.trim()
            if (title.isEmpty() || title.toByteArray(Charsets.UTF_8).size > 160) return null
            if (title.any { it.code < 0x20 || it.code in 0x7f..0x9f }) return null
            return title
        }

        @JvmStatic
        fun isSafeArtworkGameId(gameId: String): Boolean =
            SAFE_GAME_ID.matches(gameId) && gameId != "." && gameId != ".."

        internal fun artworkLibraryUpdatePath(gameId: String): String {
            if (gameId.startsWith("space.")) {
                val identity = requireNotNull(com.papi.nova.manager.WorkerLaunchContract.libraryIdentity(gameId))
                require(!com.papi.nova.manager.WorkerLaunchContract.isLauncherEntry(identity.second))
                return "/games/$gameId/space-artwork/resolve"
            }
            require(isSafeArtworkGameId(gameId))
            return "/games/$gameId/artwork/resolve"
        }

        @JvmStatic
        fun artworkPresentationKey(game: PolarisGame, kind: String): String {
            val normalizedKind = kind.trim().lowercase()
            val asset = game.artworkAsset(normalizedKind)?.takeIf { it.cached }
            return if (asset != null) {
                "manifest:${game.id}:$normalizedKind:${game.artwork?.revision.orEmpty()}:${asset.url}"
            } else if (normalizedKind == PolarisGame.ARTWORK_KIND_POSTER && game.space == null) {
                "poster:${game.id}:${game.name}:${game.posterAvailable}:${game.artwork?.revision.orEmpty()}:${game.coverUrl}"
            } else {
                "legacy:${game.id}:${game.coverUrl}"
            }
        }

        @JvmStatic
        fun isTrustedCandidatePreviewUrl(url: String, host: String, port: Int): Boolean {
            if (port !in 1..65535) return false
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            val pairedHost = host.trim().removePrefix("[").removeSuffix("]")
            if (uri.scheme != "https" || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return false
            if (!uri.host.orEmpty().equals(pairedHost, ignoreCase = true) || uri.port != port) return false
            return CANDIDATE_PREVIEW_PATH.matches(uri.rawPath.orEmpty())
        }

        @JvmStatic
        internal fun artworkRequestLogLabel(url: String): String {
            val path = runCatching { URI(url).rawPath.orEmpty() }.getOrDefault("")
            return when {
                CANDIDATE_PREVIEW_PATH.matches(path) -> "candidate-preview"
                path.startsWith("/polaris/v1/games/") && path.contains("/artwork/") -> "manifest-artwork"
                else -> "legacy-cover"
            }
        }

        @JvmStatic
        fun resolveManifestPath(host: String, port: Int, path: String): String? =
            resolveHostRelativePath(host, port, path, requiredPrefix = "/polaris/v1/")

        @JvmStatic
        fun parseArtworkCandidates(json: JSONObject, gameId: String, host: String, port: Int): List<PolarisArtworkMatchCandidate> {
            if (!isSafeArtworkGameId(gameId)) return emptyList()
            val status = json.opt("status")
            if (status !is Boolean || !status) {
                throw IOException("invalid artwork candidate search response")
            }
            val values = json.optJSONArray("candidates")
                ?: throw IOException("invalid artwork candidate search response")
            return (0 until values.length()).asSequence()
                .mapNotNull { index -> values.optJSONObject(index)?.let { parseArtworkCandidate(it, gameId, host, port) } }
                .distinctBy { "${it.provider}:${it.providerGameId}" }
                .take(5)
                .toList()
        }

        @JvmStatic
        fun parseArtworkChoices(
            json: JSONObject,
            gameId: String,
            requestedKind: String,
            host: String,
            port: Int,
        ): List<PolarisArtworkChoice> {
            if (!isSafeArtworkGameId(gameId)) return emptyList()
            val kind = requestedKind.trim().lowercase()
            if (kind !in ARTWORK_KINDS || json.opt(PolarisV1.ArtworkChoices.STATUS) != true || json.optString(PolarisV1.ArtworkChoices.KIND) != kind) {
                return emptyList()
            }
            val values = json.optJSONArray(PolarisV1.ArtworkChoices.CHOICES) ?: return emptyList()
            val prefix = "/polaris/v1/games/$gameId/artwork/candidate/"
            return (0 until values.length()).asSequence()
                .mapNotNull { values.optJSONObject(it) }
                .mapNotNull { item ->
                    val token = item.optString(PolarisV1.ArtworkChoice.SELECTION_TOKEN)
                    if (!OPAQUE_SELECTION_TOKEN.matches(token)) return@mapNotNull null
                    val path = item.optString(PolarisV1.ArtworkChoice.PREVIEW)
                    if (path != "$prefix$token/$kind") return@mapNotNull null
                    val url = resolveManifestPath(host, port, path) ?: return@mapNotNull null
                    if (!isTrustedCandidatePreviewUrl(url, host, port)) return@mapNotNull null
                    PolarisArtworkChoice(kind, token, url, item.optLong(PolarisV1.ArtworkChoice.EXPIRES_AT, 0L))
                }
                .distinctBy { it.selectionToken }
                .take(5)
                .toList()
        }

        @JvmStatic
        fun buildArtworkChoiceBody(candidate: PolarisArtworkMatchCandidate): JSONObject {
            require(candidate.provider == "steamgriddb")
            require(PROVIDER_GAME_ID.matches(candidate.providerGameId))
            val title = requireNotNull(sanitizedCandidateTitle(candidate.title))
            require(candidate.steamAppid == null || STEAM_APP_ID.matches(candidate.steamAppid))
            return JSONObject().apply {
                put("provider", "steamgriddb")
                put("provider_game_id", candidate.providerGameId)
                put("title", title)
                candidate.steamAppid?.let { put("steam_appid", it) }
            }
        }

        @JvmStatic
        fun buildArtworkMatchBody(candidate: PolarisArtworkMatchCandidate, kinds: List<String>): JSONObject {
            val selectedKinds = kinds.map { it.trim().lowercase() }
            require(selectedKinds.isNotEmpty() && selectedKinds.size <= ARTWORK_KINDS.size)
            require(selectedKinds.distinct().size == selectedKinds.size && selectedKinds.all { it in ARTWORK_KINDS })
            return buildArtworkChoiceBody(candidate).apply { put("kinds", JSONArray(selectedKinds)) }
        }

        @JvmStatic
        fun buildArtworkSelectionBody(
            candidate: PolarisArtworkMatchCandidate,
            selections: Map<String, PolarisArtworkChoice>,
        ): JSONObject {
            require(selections.isNotEmpty() && selections.size <= ARTWORK_KINDS.size)
            val tokens = linkedMapOf<String, String>()
            selections.forEach { (rawKind, choice) ->
                val kind = rawKind.trim().lowercase()
                require(kind in ARTWORK_KINDS && choice.kind == kind)
                require(OPAQUE_SELECTION_TOKEN.matches(choice.selectionToken))
                require(choice.selectionToken !in tokens.values)
                tokens[kind] = choice.selectionToken
            }
            val selected = JSONObject()
            ARTWORK_KINDS.forEach { kind -> tokens[kind]?.let { selected.put(kind, it) } }
            return buildArtworkChoiceBody(candidate).apply { put("selections", selected) }
        }

        @JvmStatic
        fun buildArtworkLibraryUpdateBody(): JSONObject = JSONObject().put("policy", "missing_or_stale")

        private fun parseArtworkCandidate(item: JSONObject, gameId: String, host: String, port: Int): PolarisArtworkMatchCandidate? {
            if (item.optString("provider") != "steamgriddb") return null
            val providerGameId = item.optString("provider_game_id")
            if (!PROVIDER_GAME_ID.matches(providerGameId)) return null
            val title = sanitizedCandidateTitle(item.optString("title")) ?: return null
            val steamAppid = item.optString("steam_appid").takeIf { STEAM_APP_ID.matches(it) }
            val releaseYear = item.optInt("release_year", 0).takeIf { it in 1970..2100 }
            val confidence = item.optDouble("confidence", 0.0).takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.0
            val previewPath = item.optJSONObject("preview")?.optString("poster").orEmpty()
            val prefix = "/polaris/v1/games/$gameId/artwork/candidate/"
            val token = previewPath.removePrefix(prefix).removeSuffix("/poster")
            val previewUrl = previewPath.takeIf {
                it.startsWith(prefix) && it.endsWith("/poster") && Regex("[0-9a-f]{32}").matches(token)
            }?.let { resolveManifestPath(host, port, it) }
            return PolarisArtworkMatchCandidate("steamgriddb", providerGameId, title, steamAppid, releaseYear, confidence, previewUrl)
        }

        private fun resolveLegacyCoverPath(host: String, port: Int, path: String): String? =
            resolveHostRelativePath(host, port, path, requiredPrefix = "/")

        private fun resolveHostRelativePath(
            host: String,
            port: Int,
            path: String,
            requiredPrefix: String,
        ): String? {
            val candidate = path.trim()
            if (candidate.isEmpty() || !candidate.startsWith("/") || candidate.startsWith("//") || '\\' in candidate) return null
            if (port !in 1..65535) return null
            return try {
                val uri = URI(candidate)
                if (uri.isAbsolute || uri.rawAuthority != null || uri.rawFragment != null) return null
                val rawPath = uri.rawPath ?: return null
                if (!rawPath.startsWith(requiredPrefix)) return null
                var decodedPath = rawPath
                repeat(4) {
                    val decoded = URLDecoder.decode(decodedPath.replace("+", "%2B"), Charsets.UTF_8.name())
                    if (decoded != decodedPath) decodedPath = decoded
                }
                if ('\\' in decodedPath || !decodedPath.startsWith(requiredPrefix)) return null
                if (decodedPath.split('/').any { it == "." || it == ".." }) return null
                val normalizedHost = host.trim().removePrefix("[").removeSuffix("]")
                val base = okhttp3.HttpUrl.Builder()
                    .scheme("https")
                    .host(normalizedHost)
                    .port(port)
                    .build()
                val resolved = base.resolve(candidate) ?: return null
                if (resolved.scheme != "https" || resolved.host != base.host || resolved.port != port) return null
                if (!resolved.encodedPath.startsWith(requiredPrefix)) return null
                resolved.toString()
            } catch (_: Exception) {
                null
            }
        }

        /**
         * The host listed this Space entry with no cover and no artwork at all, which is how it
         * says none exists: a Heroic or Lutris title today, or a launcher it ships no poster for.
         * Steam Big Picture is listed the same way by older hosts and draws a mark bundled here.
         */
        @JvmStatic
        fun hostHasNoArtworkFor(game: PolarisGame): Boolean {
            val space = game.space ?: return false
            return space.target != "big-picture-v1" && game.coverUrl.isBlank() && game.artwork == null
        }

        private val utilityIds = setOf(
            "8902cb19-674a-403d-a587-41b092e900ba", "eaac6159-089a-46a9-9e24-6436885f6610",
            "8cb5c136-da67-4f99-b4a1-f9cd35005cf4", "e16cbe1b-295d-4632-9a76-ec4180c857d3",
        )

        internal fun usesGameTitleCard(game: PolarisGame): Boolean =
            game.space == null && !game.steamBigPicture && !com.papi.nova.manager.WorkerLaunchContract.isProfileApp(game.id) &&
                game.id.lowercase() !in utilityIds && game.source != "desktop" &&
                game.category !in setOf("desktop", "utility", "launcher")

        @JvmStatic
        fun selectArtworkUrl(
            host: String,
            port: Int,
            game: PolarisGame,
            kind: String = PolarisGame.ARTWORK_KIND_POSTER,
        ): String? {
            val normalizedKind = kind.trim().lowercase()
            val space = game.space
            if (space != null) {
                val identity = com.papi.nova.manager.WorkerLaunchContract.libraryIdentity(game.id) ?: return null
                if (identity.first != space.id || identity.second != space.target ||
                    identity.second == "big-picture-v1" || normalizedKind !in setOf("poster", "hero", "logo", "icon")) return null
                // A host names a cover only where one can exist. A title from a launcher it has
                // no artwork source for carries none, and asking anyway is a request per tile
                // that can only answer 404.
                if (hostHasNoArtworkFor(game)) return null
                return resolveManifestPath(host, port, "/polaris/v1/games/${game.id}/space-artwork/$normalizedKind")
            }
            game.artworkAsset(normalizedKind)
                ?.takeIf { it.cached }
                ?.let { resolveManifestPath(host, port, it.url) }
                ?.let { return it }
            if (normalizedKind != PolarisGame.ARTWORK_KIND_POSTER || game.posterAvailable == false) return null

            val legacy = game.coverUrl.trim()
            if (legacy.startsWith("/")) {
                resolveLegacyCoverPath(host, port, legacy)?.let { return it }
            }
            if (!isSafeArtworkGameId(game.id)) return null
            return resolveManifestPath(host, port, "/polaris/v1/games/${game.id}/cover")
        }

        @JvmStatic
        fun parseArtworkResolveResponse(json: JSONObject): PolarisGame.ArtworkManifest? {
            val manifest = when {
                json.has("assets") -> json
                json.optJSONObject("artwork") != null -> json.optJSONObject("artwork")
                json.optJSONObject("game")?.optJSONObject("artwork") != null ->
                    json.optJSONObject("game")?.optJSONObject("artwork")
                json.optJSONObject("data")?.optJSONObject("artwork") != null ->
                    json.optJSONObject("data")?.optJSONObject("artwork")
                else -> json.optJSONObject("data")
                    ?.optJSONObject("game")
                    ?.optJSONObject("artwork")
            } ?: return null
            if (!manifest.has("assets")) return null
            return PolarisGameJsonAdapter.parseArtworkManifest(manifest)
        }

        @JvmStatic
        fun parseArtworkLibraryUpdateResponse(json: JSONObject): PolarisArtworkUpdateResult? {
            val manifest = parseArtworkResolveResponse(json) ?: return null
            val resolution = json.optJSONObject("resolution") ?: return null
            val status = when (resolution.optString("status")) {
                "healthy" -> PolarisArtworkUpdateStatus.HEALTHY
                "updated" -> PolarisArtworkUpdateStatus.UPDATED
                "custom_preserved" -> PolarisArtworkUpdateStatus.CUSTOM_PRESERVED
                "partial_failure" -> PolarisArtworkUpdateStatus.PARTIAL_FAILURE
                else -> return null
            }
            fun parseKinds(name: String): List<String>? {
                val values = resolution.optJSONArray(name) ?: return null
                if (values.length() > ARTWORK_KINDS.size) return null
                val kinds = (0 until values.length()).map { values.optString(it) }
                if (kinds.any { it !in ARTWORK_KINDS } || kinds.distinct().size != kinds.size) return null
                return kinds
            }
            val requested = parseKinds("requested_kinds") ?: return null
            val remaining = parseKinds("remaining_kinds") ?: return null
            if (remaining.any { it !in requested }) return null
            return PolarisArtworkUpdateResult(manifest, status, requested, remaining)
        }

        @JvmStatic
        fun buildOptimizationPath(
            device: String,
            game: String,
            preference: String = "",
            mode: String = "",
            topologyLocked: Boolean = false,
            mirrorDesktop: Boolean = false,
            forcePrivateAfterSteamClose: Boolean = false,
            width: Int = 0,
            height: Int = 0,
            fps: Float = 0f,
            displayLocked: Boolean = false,
            bitrateKbps: Int = 0,
            bitrateLocked: Boolean = false,
            hdr: Boolean? = null,
            clientMaxFps: Float = 0f,
            encoderBackend: String = "",
            /**
             * The codec this launch will decode, for the host's HDR prediction only (#776): hevc,
             * av1, h264 or pyrowave. Blank under Auto, which the host negotiates at launch.
             */
            codec: String = ""
        ): String {
            val preferenceParam = preference
                .takeIf { it.isNotBlank() }
                ?.let { "&preference=${java.net.URLEncoder.encode(it, "UTF-8")}" }
                ?: ""
            // Omitted when blank: an absent mode is the host's legacy cache bucket.
            val modeParam = mode
                .takeIf { it.isNotBlank() }
                ?.let { "&mode=${java.net.URLEncoder.encode(it, "UTF-8")}" }
                ?: ""
            val topologyLockParam = if (topologyLocked) "&topology_locked=1" else ""
            val mirrorDesktopParam = if (mirrorDesktop) "&mirrorDesktop=1" else ""
            val forcePrivateParam = if (forcePrivateAfterSteamClose) {
                "&closeDesktopSteamForPrivate=1&launchMode=force_private_stream"
            } else {
                ""
            }
            val displayParam = if (width > 0 && height > 0 && fps > 0f) {
                "&width=$width&height=$height&fps=$fps"
            } else {
                ""
            }
            val displayLockParam = if (displayLocked && displayParam.isNotEmpty()) "&display_locked=1" else ""
            val bitrateParam = bitrateKbps.takeIf { it > 0 }?.let { "&bitrate_kbps=$it" } ?: ""
            val bitrateLockParam = if (bitrateLocked && bitrateKbps > 0) "&bitrate_locked=1" else ""
            val hdrParam = hdr?.let { "&hdr=${if (it) 1 else 0}" } ?: ""
            val clientMaxFpsParam = clientMaxFps
                .takeIf { it > 0f && it.isFinite() }
                ?.let { "&client_max_fps=$it" }
                ?: ""
            val encoderParam = PolarisClientSettings.normalizeEncoderBackend(encoderBackend)
                ?.let { "&encoder=${java.net.URLEncoder.encode(it, "UTF-8")}" }
                ?: ""
            // Only a codec Polaris names; anything else would be read there as Auto anyway.
            val codecParam = codec.trim().lowercase(java.util.Locale.US)
                .takeIf { it in setOf("hevc", "av1", "h264", "pyrowave") }
                ?.let { "&codec=$it" }
                ?: ""
            return "/optimize?device=${java.net.URLEncoder.encode(device, "UTF-8")}" +
                "&game=${java.net.URLEncoder.encode(game, "UTF-8")}" +
                preferenceParam +
                modeParam +
                topologyLockParam +
                mirrorDesktopParam +
                forcePrivateParam +
                displayParam +
                displayLockParam +
                bitrateParam +
                bitrateLockParam +
                hdrParam +
                clientMaxFpsParam +
                encoderParam +
                codecParam
        }

        private fun parseStringArray(array: org.json.JSONArray?): List<String> {
            if (array == null) return emptyList()
            return (0 until array.length()).mapNotNull { index ->
                array.optString(index).takeIf { it.isNotBlank() }
            }
        }

        private fun strictString(json: JSONObject?, key: String): String =
            (json?.opt(key) as? String).orEmpty()

        private fun strictBoolean(json: JSONObject?, key: String): Boolean =
            json?.opt(key) as? Boolean ?: false

        @JvmStatic
        internal fun parseTypedRejection(
            httpStatus: Int,
            body: String,
            mutationEnvelope: Boolean,
        ): PolarisApiRejection? {
            if (httpStatus < 400 || body.isBlank()) return null
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
            if (json.opt("status") !is Boolean || strictBoolean(json, "status")) return null
            if (mutationEnvelope) {
                if (json.opt("changed") !is Boolean || strictBoolean(json, "changed")) return null
                if (strictString(json, "state").isBlank()) return null
            }
            val code = strictString(json, "code").trim().take(96)
            val error = strictString(json, "error")
                .replace(Regex("[\\r\\n\\t]+"), " ")
                .trim()
                .take(320)
            if (code.isBlank() || error.isBlank()) return null
            return PolarisApiRejection(httpStatus, code, error)
        }

        private fun strictIntOrNull(json: JSONObject?, key: String): Int? {
            val number = json?.opt(key) as? Number ?: return null
            val value = number.toDouble()
            if (!value.isFinite() || value % 1.0 != 0.0 || value < Int.MIN_VALUE || value > Int.MAX_VALUE) {
                return null
            }
            return value.toInt()
        }

        private fun strictInt(json: JSONObject?, key: String): Int =
            strictIntOrNull(json, key) ?: 0

        private fun strictLong(json: JSONObject?, key: String): Long {
            val number = json?.opt(key) as? Number ?: return 0L
            val value = number.toDouble()
            if (!value.isFinite() || value % 1.0 != 0.0 || value < 0.0 || value > Long.MAX_VALUE.toDouble()) {
                return 0L
            }
            return number.toLong()
        }

        private fun strictOptionalNonNegativeLong(json: JSONObject, key: String): Long {
            if (!json.has(key)) return 0L
            val number = json.opt(key) as? Number
                ?: throw JSONException("$key must be an integer")
            val value = number.toDouble()
            if (!value.isFinite() || value % 1.0 != 0.0 || value < 0.0 ||
                value > Long.MAX_VALUE.toDouble()
            ) {
                throw JSONException("$key must be a non-negative integer")
            }
            return number.toLong()
        }

        private fun strictDouble(json: JSONObject?, key: String): Double? {
            val value = (json?.opt(key) as? Number)?.toDouble() ?: return null
            return value.takeIf { it.isFinite() }
        }

        private fun parseModeOptions(array: org.json.JSONArray?): List<PolarisClientSettings.ModeOption> {
            if (array == null) return emptyList()
            return (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let { mode ->
                    PolarisClientSettings.ModeOption(
                        value = mode.optString(PolarisV1.ClientSettingsModeOption.VALUE, ""),
                        label = mode.optString(PolarisV1.ClientSettingsModeOption.LABEL, ""),
                        available = mode.optBoolean(PolarisV1.ClientSettingsModeOption.AVAILABLE, true),
                        restartRequired = mode.optBoolean(PolarisV1.ClientSettingsModeOption.RESTART_REQUIRED, true),
                        reason = mode.optString(PolarisV1.ClientSettingsModeOption.REASON, ""),
                        group = mode.optString(PolarisV1.ClientSettingsModeOption.GROUP, ""),
                        unavailableReason = mode.optString(PolarisV1.ClientSettingsModeOption.UNAVAILABLE_REASON, ""),
                        sessionOverridable = mode.optBoolean(PolarisV1.ClientSettingsModeOption.SESSION_OVERRIDABLE, true),
                        hdrHint = modeHdrHint(mode),
                    )
                }
            }
        }

        private fun parseEncoderOptions(array: org.json.JSONArray?): List<PolarisClientSettings.EncoderOption> {
            if (array == null) return emptyList()
            val seen = linkedSetOf<String>()
            return (0 until array.length()).mapNotNull { index ->
                val encoder = array.optJSONObject(index) ?: return@mapNotNull null
                val value = PolarisClientSettings.normalizeEncoderBackend(
                    encoder.opt(PolarisV1.ClientSettingsEncoderOption.VALUE) as? String,
                ) ?: return@mapNotNull null
                if (!seen.add(value)) return@mapNotNull null
                PolarisClientSettings.EncoderOption(
                    value = value,
                    label = (encoder.opt(PolarisV1.ClientSettingsEncoderOption.LABEL) as? String).orEmpty(),
                    available = encoder.opt(PolarisV1.ClientSettingsEncoderOption.AVAILABLE) as? Boolean ?: false,
                    experimental = encoder.opt(PolarisV1.ClientSettingsEncoderOption.EXPERIMENTAL) as? Boolean ?: false,
                    fallbackAllowed = encoder.opt(PolarisV1.ClientSettingsEncoderOption.FALLBACK_ALLOWED) as? Boolean ?: false,
                    runtimeValidation = (encoder.opt(PolarisV1.ClientSettingsEncoderOption.RUNTIME_VALIDATION) as? String).orEmpty(),
                    reason = (encoder.opt(PolarisV1.ClientSettingsEncoderOption.REASON) as? String).orEmpty(),
                )
            }
        }

        /**
         * Launch preflight needs the current typed catalog, not merely a JSON body that
         * can be coerced into default settings. Missing or malformed authority must make
         * the update nullable so Game Detail stays in its retry gate.
         */
        @JvmStatic
        internal fun hasTypedLaunchModeAuthority(json: JSONObject): Boolean {
            val settingsJson = json.optJSONObject("client_settings") ?: json
            if (strictIntOrNull(settingsJson, "version") != 1) return false
            val desired = settingsJson.optJSONObject("desired") ?: return false
            val effective = settingsJson.optJSONObject("effective") ?: return false
            val capabilities = settingsJson.optJSONObject("capabilities") ?: return false
            val modes = capabilities.opt("modes") as? JSONArray ?: return false
            if (modes.length() == 0) return false

            val knownModes = setOf(
                PolarisGame.MODE_HEADLESS_STREAM,
                PolarisGame.MODE_HOST_VIRTUAL_DISPLAY,
                PolarisGame.MODE_DESKTOP_DISPLAY,
                PolarisGame.MODE_DESKTOP_TAKEOVER,
                PolarisGame.MODE_WINDOWED_STREAM,
                PolarisGame.MODE_GAMESCOPE_STREAM,
                PolarisGame.MODE_HEADLESS_DONGLE,
            )
            val catalogModes = linkedSetOf<String>()
            for (index in 0 until modes.length()) {
                val mode = modes.optJSONObject(index) ?: return false
                val value = (mode.opt(PolarisV1.ClientSettingsModeOption.VALUE) as? String)
                    ?.let(PolarisGame::normalizeLaunchMode)
                    ?.takeIf { it in knownModes }
                    ?: return false
                if (mode.opt(PolarisV1.ClientSettingsModeOption.AVAILABLE) !is Boolean ||
                    (mode.has(PolarisV1.ClientSettingsModeOption.SESSION_OVERRIDABLE) && mode.opt(PolarisV1.ClientSettingsModeOption.SESSION_OVERRIDABLE) !is Boolean) ||
                    !catalogModes.add(value)
                ) {
                    return false
                }
            }

            val desiredMode = (desired.opt("stream_display_mode") as? String)
                ?.let(PolarisGame::normalizeLaunchMode)
                .orEmpty()
            val effectiveMode = (effective.opt("stream_display_mode") as? String)
                ?.let(PolarisGame::normalizeLaunchMode)
                .orEmpty()
            return desiredMode in catalogModes && effectiveMode in catalogModes
        }

        @JvmStatic
        fun parseClientSettingsResponse(json: JSONObject): PolarisClientSettings {
            val settingsJson = json.optJSONObject("client_settings") ?: json
            val desired = settingsJson.optJSONObject("desired")
            val effective = settingsJson.optJSONObject("effective")
            val capabilities = settingsJson.optJSONObject("capabilities")

            return PolarisClientSettings(
                version = settingsJson.optInt("version", 1),
                revision = settingsJson.optString("revision", ""),
                desired = PolarisClientSettings.Desired(
                    streamDisplayMode = desired?.optString("stream_display_mode", "") ?: "",
                    streamDisplayModeLabel = desired?.optString("stream_display_mode_label", "") ?: "",
                    streamDisplayModeReason = desired?.optString("stream_display_mode_reason", "") ?: "",
                    displayMode = desired?.optString("display_mode", "") ?: "",
                    virtualDisplayMode = desired?.optString("virtual_display_mode", "") ?: "",
                    virtualDisplayScale = desired?.optDouble("virtual_display_scale", 0.0)
                        ?.takeIf { !it.isNaN() } ?: 0.0,
                    targetBitrateKbps = desired?.optInt("target_bitrate_kbps", 0) ?: 0,
                    aiAutoQualityEnabled = desired?.let {
                        it.optBoolean(
                            "ai_auto_quality_enabled",
                            it.optBoolean("ai_optimizer_enabled", false) ||
                                it.optBoolean("adaptive_bitrate_enabled", false)
                        )
                    } ?: false,
                    adaptiveBitrateEnabled = desired?.optBoolean("adaptive_bitrate_enabled", false) ?: false,
                    aiOptimizerEnabled = desired?.optBoolean("ai_optimizer_enabled", false) ?: false,
                    disconnectResumeTimeoutSeconds = desired?.optInt("disconnect_resume_timeout_seconds", 300) ?: 300
                ),
                effective = PolarisClientSettings.Effective(
                    streamDisplayMode = effective?.optString("stream_display_mode", "") ?: "",
                    streamDisplayModeLabel = effective?.optString("stream_display_mode_label", "") ?: "",
                    streamDisplayModeReason = effective?.optString("stream_display_mode_reason", "") ?: "",
                    displayMode = effective?.optString("display_mode", "") ?: "",
                    targetBitrateKbps = effective?.optInt("target_bitrate_kbps", 0) ?: 0,
                    aiAutoQualityEnabled = effective?.let {
                        it.optBoolean(
                            "ai_auto_quality_enabled",
                            it.optBoolean("ai_optimizer_enabled", false) ||
                                it.optBoolean("adaptive_bitrate_enabled", false)
                        )
                    } ?: false,
                    adaptiveBitrateEnabled = effective?.optBoolean("adaptive_bitrate_enabled", false) ?: false,
                    adaptiveTargetBitrateKbps = effective?.optInt("adaptive_target_bitrate_kbps", 0) ?: 0,
                    aiOptimizerEnabled = effective?.optBoolean("ai_optimizer_enabled", false) ?: false,
                    disconnectResumeTimeoutSeconds = effective?.optInt("disconnect_resume_timeout_seconds", 300) ?: 300,
                    capturePath = effective?.optString("capture_path", "") ?: "",
                    captureGpuNative = effective?.optBoolean("capture_gpu_native", false) ?: false
                ),
                capabilities = PolarisClientSettings.Capabilities(
                    modes = parseModeOptions(capabilities?.optJSONArray("modes")),
                    encoders = parseEncoderOptions(capabilities?.optJSONArray("encoders")),
                    sessionEncoderOverride = strictBoolean(capabilities, "session_encoder_override"),
                    displayModeOverride = capabilities?.optBoolean("display_mode_override", false) ?: false,
                    targetBitrateOverride = capabilities?.optBoolean("target_bitrate_override", false) ?: false,
                    aiAutoQualityControl = capabilities?.let {
                        when {
                            it.has("ai_auto_quality_control") -> it.optBoolean("ai_auto_quality_control", false)
                            else -> it.optBoolean("ai_optimizer_control", false) ||
                                it.optBoolean("adaptive_bitrate_control", false)
                        }
                    } ?: false,
                    adaptiveBitrateControl = capabilities?.optBoolean("adaptive_bitrate_control", false) ?: false,
                    aiOptimizerControl = capabilities?.optBoolean("ai_optimizer_control", false) ?: false,
                    disconnectResumeTimeoutControl = capabilities?.optBoolean("disconnect_resume_timeout_control", false) ?: false
                ),
                relaunchRequired = settingsJson.optBoolean("relaunch_required", false)
            )
        }

        @JvmStatic
        internal fun buildClientSettingsBody(
            syncMode: String,
            manualOverride: Boolean,
            deviceCapabilities: JSONObject?,
            clientRuntime: JSONObject?,
            appliedStreamSettings: JSONObject?,
            clientPresentation: JSONObject?,
            displaySession: DisplayPreviewSession? = null
        ): JSONObject = JSONObject().apply {
            put("sync_mode", syncMode)
            put("manual_override", manualOverride)
            deviceCapabilities?.let { put("device_capabilities", it) }
            clientRuntime?.let { put("client_runtime", it) }
            appliedStreamSettings?.let { put("applied_stream_settings", it) }
            clientPresentation?.let { put("client_presentation", it) }
            if (deviceCapabilities?.has("display_preview") == true && displaySession != null) {
                put("app_session_id", displaySession.appSessionId)
                put("session_generation", displaySession.generation)
            }
        }

        @JvmStatic
        fun buildClientSettingsBodyForTest(
            syncMode: String,
            manualOverride: Boolean,
            deviceCapabilities: JSONObject?,
            clientRuntime: JSONObject?,
            appliedStreamSettings: JSONObject?,
            clientPresentation: JSONObject?
        ): JSONObject = buildClientSettingsBody(
            syncMode = syncMode,
            manualOverride = manualOverride,
            deviceCapabilities = deviceCapabilities,
            clientRuntime = clientRuntime,
            appliedStreamSettings = appliedStreamSettings,
            clientPresentation = clientPresentation
        )

        @JvmStatic
        fun buildClientSettingsUpdateBody(
            streamDisplayMode: String? = null,
            displayMode: String? = null,
            clearDisplayMode: Boolean = false,
            virtualDisplayMode: String? = null,
            clearVirtualDisplayMode: Boolean = false,
            virtualDisplayScale: Double? = null,
            clearVirtualDisplayScale: Boolean = false,
            targetBitrateKbps: Int? = null,
            clearTargetBitrate: Boolean = false,
            adaptiveBitrateEnabled: Boolean? = null,
            aiOptimizerEnabled: Boolean? = null,
            aiAutoQualityEnabled: Boolean? = null,
            disconnectResumeTimeoutSeconds: Int? = null
        ): JSONObject {
            return JSONObject().apply {
                streamDisplayMode
                    ?.let { PolarisStreamDisplayMode.normalize(it) }
                    ?.takeIf { it.isNotBlank() }
                    ?.let { put("stream_display_mode", it) }
                displayMode?.let { put("display_mode", it) }
                if (clearDisplayMode) put("clear_display_mode", true)
                virtualDisplayMode?.let { put("virtual_display_mode", it) }
                if (clearVirtualDisplayMode) put("clear_virtual_display_mode", true)
                virtualDisplayScale?.let { put("virtual_display_scale", it) }
                if (clearVirtualDisplayScale) put("clear_virtual_display_scale", true)
                targetBitrateKbps?.let { put("target_bitrate_kbps", it) }
                if (clearTargetBitrate) put("clear_target_bitrate", true)
                aiAutoQualityEnabled?.let {
                    put("ai_auto_quality_enabled", it)
                    if (adaptiveBitrateEnabled == null) put("adaptive_bitrate_enabled", it)
                    if (aiOptimizerEnabled == null) put("ai_optimizer_enabled", it)
                }
                adaptiveBitrateEnabled?.let { put("adaptive_bitrate_enabled", it) }
                aiOptimizerEnabled?.let { put("ai_optimizer_enabled", it) }
                disconnectResumeTimeoutSeconds?.let { put("disconnect_resume_timeout_seconds", it) }
            }
        }

        @JvmStatic
        fun buildOptimizerProfileClearBody(device: String, game: String): JSONObject {
            return JSONObject().apply {
                put("device", device)
                put("game", game)
            }
        }

        @JvmStatic
        fun buildMangoHudUpdateBody(gameId: String, enabled: Boolean): JSONObject {
            return JSONObject().apply {
                put("game_id", gameId)
                put("mangohud", enabled)
            }
        }

        @JvmStatic
        fun buildSteamLaunchModeUpdateBody(gameId: String, mode: String): JSONObject {
            return JSONObject().apply {
                put("game_id", gameId)
                put("mode", PolarisGame.SteamLaunchContract.normalizeMode(mode))
            }
        }

        private fun parseSyncValues(json: JSONObject?): PolarisSessionStatus.SyncValues {
            if (json == null) return PolarisSessionStatus.SyncValues()
            return PolarisSessionStatus.SyncValues(
                streamDisplayMode = json.optString("stream_display_mode", ""),
                displayMode = json.optString("display_mode", ""),
                targetBitrateKbps = json.optInt("target_bitrate_kbps", 0),
                adaptiveTargetBitrateKbps = json.optInt("adaptive_target_bitrate_kbps", 0),
                adaptiveBitrateEnabled = json.optBoolean("adaptive_bitrate_enabled", false),
                aiOptimizerEnabled = json.optBoolean("ai_optimizer_enabled", false),
                preferredCodec = json.optString("preferred_codec", ""),
                hdr = if (json.has("hdr")) json.optBoolean("hdr") else null
            )
        }

        private fun parseAutoQualityPolicy(json: JSONObject?): PolarisSessionStatus.AutoQualityPolicy {
            if (json == null) return PolarisSessionStatus.AutoQualityPolicy()
            val suggested = json.optJSONObject("suggested_profile")
            val components = json.optJSONObject("components")
            return PolarisSessionStatus.AutoQualityPolicy(
                enabled = json.optBoolean(
                    "enabled",
                    components?.optBoolean("optimizer_active", false) == true ||
                        components?.optBoolean("adaptive_bitrate_active", false) == true
                ),
                state = json.optString("state", ""),
                blockedReason = json.optString("blocked_reason", "none"),
                liveBitrateKbps = json.optInt("live_bitrate_kbps", 0),
                qualityCapKbps = json.optInt("quality_cap_kbps", 0),
                adaptiveBitrateActive = components?.optBoolean("adaptive_bitrate_active", false) ?: false,
                optimizerActive = components?.optBoolean("optimizer_active", false) ?: false,
                adaptiveState = components?.optString("adaptive_state", "") ?: "",
                adaptiveReason = components?.optString("adaptive_reason", "") ?: "",
                relaunchRequired = json.optBoolean("relaunch_required", false),
                canRecoverLive = json.optBoolean("can_recover_live", false),
                summary = json.optString("summary", ""),
                detail = json.optString("detail", ""),
                suggestedTargetFps = suggested?.optDouble("target_fps", 0.0) ?: 0.0,
                suggestedBitrateKbps = suggested?.optInt("target_bitrate_kbps", 0) ?: 0,
                suggestedCodec = suggested?.optString("preferred_codec", "") ?: "",
                suggestedDisplayMode = suggested?.optString("display_mode", "") ?: "",
                suggestedHdr = if (suggested?.has("hdr") == true) suggested.optBoolean("hdr") else null
            )
        }

        private fun parseProfileState(json: JSONObject?): PolarisSessionStatus.ProfileState {
            if (json == null) return PolarisSessionStatus.ProfileState()
            val currentProfile = json.optJSONObject("current_profile")
            val lastResult = json.optJSONObject("last_result")
            val actions = json.optJSONObject("actions")
            return PolarisSessionStatus.ProfileState(
                state = json.optString("state", ""),
                label = json.optString("label", ""),
                reason = json.optString("reason", ""),
                source = json.optString("source", ""),
                cacheStatus = json.optString("cache_status", ""),
                confidence = json.optString("confidence", ""),
                preference = json.optString("preference", "auto"),
                preferenceLabel = json.optString("preference_label", "Auto"),
                preferenceApplied = json.optBoolean("preference_applied", true),
                preferenceNote = json.optString("preference_note", ""),
                currentProfile = PolarisSessionStatus.ProfileState.ProfileValues(
                    displayMode = currentProfile?.optString("display_mode", "") ?: "",
                    targetBitrateKbps = currentProfile?.optInt("target_bitrate_kbps", 0) ?: 0,
                    targetFps = currentProfile?.optDouble("target_fps", 0.0) ?: 0.0,
                    preferredCodec = currentProfile?.optString("preferred_codec", "") ?: "",
                    hdr = if (currentProfile?.has("hdr") == true) currentProfile.optBoolean("hdr") else null
                ),
                lastResult = PolarisSessionStatus.ProfileState.LastResult(
                    grade = lastResult?.optString("grade", "") ?: "",
                    sessionCount = lastResult?.optInt("session_count", 0) ?: 0,
                    deliveredFps = lastResult?.optDouble("delivered_fps", 0.0) ?: 0.0,
                    targetFps = lastResult?.optDouble("target_fps", 0.0) ?: 0.0,
                    lowOnePercentFps = lastResult?.optDouble("low_1_percent_fps", 0.0) ?: 0.0,
                    minFps = lastResult?.optDouble("min_fps", 0.0) ?: 0.0,
                    framePacingBadPct = lastResult?.optDouble("frame_pacing_bad_pct", 0.0) ?: 0.0,
                    primaryIssue = lastResult?.optString("primary_issue", "") ?: "",
                    sampleConfidence = lastResult?.optString("sample_confidence", "") ?: "",
                    updatedAt = lastResult?.optLong("updated_at", 0L) ?: 0L
                ),
                actions = PolarisSessionStatus.ProfileState.Actions(
                    canReset = actions?.optBoolean("can_reset", false) ?: false,
                    canRetryQuality = actions?.optBoolean("can_retry_quality", false) ?: false,
                    canKeepRecovery = actions?.optBoolean("can_keep_recovery", false) ?: false,
                    canChangePreference = actions?.optBoolean("can_change_preference", true) ?: true
                )
            )
        }

        private fun parseLinuxGpuProfile(json: JSONObject?): PolarisSessionStatus.LinuxGpuProfile? {
            if (json == null) return null
            val hasAnyField = listOf(
                PolarisV1.LinuxGpuProfile.ENCODER_API,
                PolarisV1.LinuxGpuProfile.ENCODER_ADAPTER,
                PolarisV1.LinuxGpuProfile.CAPTURE_DEVICE,
                PolarisV1.LinuxGpuProfile.ADAPTER_MATCHES_CAPTURE_DEVICE,
                PolarisV1.LinuxGpuProfile.GPU_NATIVE_REQUESTED,
                PolarisV1.LinuxGpuProfile.GPU_NATIVE_ATTEMPTED,
                PolarisV1.LinuxGpuProfile.GPU_NATIVE_SUCCEEDED,
                PolarisV1.LinuxGpuProfile.VAAPI_VENDOR
            ).any(json::has)
            if (!hasAnyField) return null
            return PolarisSessionStatus.LinuxGpuProfile(
                encoderApi = json.optString(PolarisV1.LinuxGpuProfile.ENCODER_API, ""),
                encoderAdapter = json.optString(PolarisV1.LinuxGpuProfile.ENCODER_ADAPTER, ""),
                captureDevice = json.optString(PolarisV1.LinuxGpuProfile.CAPTURE_DEVICE, ""),
                adapterMatchesCaptureDevice = json.optBoolean(PolarisV1.LinuxGpuProfile.ADAPTER_MATCHES_CAPTURE_DEVICE, true),
                crossGpuDmabufRisk = json.optBoolean(PolarisV1.LinuxGpuProfile.CROSS_GPU_DMABUF_RISK, false),
                gpuNativeRequested = json.optBoolean(PolarisV1.LinuxGpuProfile.GPU_NATIVE_REQUESTED, false),
                gpuNativeAttempted = json.optBoolean(PolarisV1.LinuxGpuProfile.GPU_NATIVE_ATTEMPTED, false),
                gpuNativeSucceeded = json.optBoolean(PolarisV1.LinuxGpuProfile.GPU_NATIVE_SUCCEEDED, false),
                vaapiVendor = json.optString(PolarisV1.LinuxGpuProfile.VAAPI_VENDOR, "")
            )
        }

        @JvmStatic
        fun parseUnlockResponse(json: JSONObject): Boolean =
            json.optBoolean("success", false)

        /**
         * The host_power block, from the capabilities response or from
         * /polaris/v1/host/power. A host that serves neither reads as a host
         * that cannot sleep, which is the safe answer.
         */
        @JvmStatic
        fun parseHostPower(json: JSONObject): PolarisCapabilities.HostPower =
            PolarisCapabilities.HostPower(
                sleepSupported = json.optBoolean(PolarisV1.HostPower.SLEEP_SUPPORTED, false),
                sleepEnabled = json.optBoolean(PolarisV1.HostPower.SLEEP_ENABLED, false),
                sleepPermitted = json.optBoolean(PolarisV1.HostPower.SLEEP_PERMITTED, false),
                sleepBlockedReason = json.optString(PolarisV1.HostPower.SLEEP_BLOCKED_REASON, ""),
                sleepBlockedMessage = json.optString(PolarisV1.HostPower.SLEEP_BLOCKED_MESSAGE, ""),
                sleepEndpoint = json.optString(PolarisV1.HostPower.SLEEP_ENDPOINT, ""),
                lastSleepOutcome = json.optString(PolarisV1.HostPower.LAST_SLEEP_OUTCOME, ""),
                lastSleepReason = json.optString(PolarisV1.HostPower.LAST_SLEEP_REASON, ""),
                lastSleepMessage = json.optString(PolarisV1.HostPower.LAST_SLEEP_MESSAGE, ""),
                lastSleepAt = json.optLong(PolarisV1.HostPower.LAST_SLEEP_AT, 0L),
            )

        /**
         * At most [maxBytes] of [body], or null when it is longer: a declared length over the
         * limit is refused unread, and an undeclared or chunked one is read only to one byte past
         * the limit, never to its end.
         */
        @JvmStatic
        internal fun readBoundedBody(
            body: okhttp3.ResponseBody,
            maxBytes: Long = com.papi.nova.network.HostConnectionEvidence.MAX_BODY_BYTES,
        ): String? {
            if (body.contentLength() > maxBytes) return null
            val source = body.source()
            return if (source.request(maxBytes + 1)) null else source.buffer.readUtf8()
        }

        @JvmStatic
        fun parseCapabilitiesResponse(json: JSONObject): PolarisCapabilities {
            val features = json.optJSONObject("features")
            val capture = json.optJSONObject("capture")
            val aiAutoQuality = features?.let {
                if (it.has("ai_auto_quality")) {
                    it.optBoolean("ai_auto_quality", false)
                } else {
                    it.optBoolean("ai_optimizer", false)
                }
            } ?: false
            val aiAutoQualityControl = features?.let {
                if (it.has("ai_auto_quality_control")) {
                    it.optBoolean("ai_auto_quality_control", false)
                } else {
                    it.optBoolean("ai_optimizer_control", false) ||
                        it.optBoolean("adaptive_bitrate_control", false)
                }
            } ?: false

            return PolarisCapabilities(
                server = json.optString("server", ""),
                version = json.optString("version", ""),
                features = PolarisCapabilities.Features(
                    aiOptimizer = features?.optBoolean("ai_optimizer") ?: false,
                    aiAutoQuality = aiAutoQuality,
                    aiAutoQualityControl = aiAutoQualityControl,
                    aiOptimizerControl = features?.optBoolean("ai_optimizer_control") ?: false,
                    adaptiveBitrateControl = features?.optBoolean("adaptive_bitrate_control") ?: false,
                    gameLibrary = features?.optBoolean("game_library") ?: false,
                    sessionLifecycle = features?.optBoolean("session_lifecycle") ?: false,
                    deviceProfiles = features?.optBoolean("device_profiles") ?: false,
                    streamPolicy = features?.optBoolean("stream_policy_v1") ?: false,
                    clientSettings = features?.optBoolean("client_settings_v1") ?: false,
                    optimizerSync = features?.optBoolean("optimizer_sync_v1") ?: false,
                    resolvedProfileProvenance = strictBoolean(features, "resolved_profile_provenance_v1"),
                    expectedTopologyAssertion = strictBoolean(features, "expected_topology_assertion_v1"),
                    encoderBackendSelection = strictBoolean(features, "encoder_backend_selection_v1"),
                    lockScreenControl = features?.optBoolean("lock_screen_control") ?: false,
                    cursorVisibilityControl = features?.optBoolean("cursor_visibility_control") ?: false,
                    liveMediaTelemetry = strictBoolean(features, "live_media_telemetry_v1"),
                    liveMediaFrameSubmissionV1 = LiveMediaTelemetryBody.frameSubmissionSupported(features),
                    doctorV2Shadow = features?.optBoolean("doctor_v2_shadow_v1") ?: false,
                    doctorV2ShadowEnabled = features?.optBoolean("doctor_v2_shadow_enabled") ?: false,
                    doctorTrials = features?.optBoolean("doctor_trials_v1") ?: false,
                    doctorTrialsEnabled = features?.optBoolean("doctor_trials_enabled") ?: false,
                    hostSleep = features?.optBoolean("host_sleep_v1") ?: false,
                    pyrowaveAdviceV1 = strictBoolean(features, "pyrowave_advice_v1"),
                    bitrateUnitsV1 = strictBoolean(features, "bitrate_units_v1"),
                    manualBitrateMaxKbps = com.papi.nova.preferences.NovaBitrateAdvice.manualMaximum(
                        strictIntOrNull(features, "manual_bitrate_max_kbps")),
                    networkConnectionV1 = strictBoolean(features, "network_connection_v1"),
                    doctorAiExplanationV1 = strictBoolean(features, "doctor_ai_explanation_v1")
                ),
                capture = PolarisCapabilities.CaptureInfo(
                    backend = capture?.optString("backend", "") ?: "",
                    compositor = capture?.optString("compositor", "") ?: "",
                    maxResolution = capture?.optString("max_resolution", "") ?: "",
                    maxFps = capture?.optInt("max_fps", 0) ?: 0,
                    pyrowaveUnavailable = capture?.optJSONObject("pyrowave_unavailable")?.let { unavailable ->
                        val reason = unavailable.opt("reason") as? String
                        val message = unavailable.opt("message") as? String
                        if (reason.isNullOrBlank() || message.isNullOrBlank()) null else
                            PolarisCapabilities.PyrowaveUnavailable(reason.take(128), message.take(512))
                    },
                    codecs = capture?.optJSONArray("codecs")?.let { arr ->
                        (0 until arr.length()).map { arr.getString(it) }
                    } ?: emptyList()
                ),
                hostPower = parseHostPower(json.optJSONObject("host_power") ?: JSONObject())
            )
        }

        @JvmStatic
        fun supportsDeterministicLaunchContract(capabilities: PolarisCapabilities): Boolean =
            capabilities.features.resolvedProfileProvenance &&
                capabilities.features.expectedTopologyAssertion

        /**
         * Map a serverinfo <state> value to a host family. Polaris reports
         * POLARIS_SERVER_FREE / POLARIS_SERVER_BUSY; a stock GameStream host
         * reports SUNSHINE_SERVER_*, MJOLNIR* or similar. A blank or missing
         * value is ambiguous and must not identify a host either way.
         */
        @JvmStatic
        fun launchHostFamilyFromServerState(state: String?): PolarisServerFamily {
            val trimmed = state?.trim().orEmpty()
            if (trimmed.isEmpty()) return PolarisServerFamily.UNKNOWN
            return if (trimmed.startsWith("POLARIS_SERVER", ignoreCase = true)) {
                PolarisServerFamily.POLARIS
            } else {
                PolarisServerFamily.STOCK
            }
        }

        private fun parseDoctorStatus(
            doctor: JSONObject?,
            health: JSONObject?,
            aiDoctor: JSONObject?
        ): PolarisSessionStatus.DoctorStatus {
            val explanation = aiDoctor?.optJSONObject("explanation")
                ?.takeIf { strictBoolean(aiDoctor, "status") }
            val doctorVersion = strictInt(doctor, "version")
            val doctorResultId = strictString(doctor, "result_id")
            val authoritativeDoctor = doctorVersion >= 2 && doctorResultId.isNotBlank()
            val doctorPrimaryIssue = strictString(doctor, "primary_issue")
            val primaryIssue = if (authoritativeDoctor) {
                doctorPrimaryIssue.ifBlank { "none" }
            } else {
                doctorPrimaryIssue.takeIf { it.isNotBlank() }
                    ?: health?.optString("primary_issue", "")
                    ?: ""
            }
            val deterministicDoctorSummary = strictString(doctor, "summary").takeIf { it.isNotBlank() }
                ?: strictString(doctor, "simple_state").takeIf { it.isNotBlank() }
                ?: strictString(doctor, "diagnosis").takeIf { it.isNotBlank() }
            val likelyCause = deterministicDoctorSummary
                ?: if (authoritativeDoctor) {
                    if (primaryIssue.equals("none", ignoreCase = true)) {
                        "No confirmed issue"
                    } else {
                        "Review the measured Doctor evidence"
                    }
                } else {
                    health?.optString("summary", "").orEmpty()
                }
            val evidenceItems = parseDoctorEvidenceItems(doctor)
            val evidence = parseDoctorEvidence(doctor)
            val recommendation = doctor?.optJSONObject("recommendation")
            val safeAction = doctor?.optJSONObject("safe_recovery_action")
            val actionPayload = safeAction?.optJSONObject("payload_preview")
            val actionVerification = safeAction?.optJSONObject("verification")
            val actionUndo = safeAction?.optJSONObject("undo")
            val explanationSource = aiDoctor?.optJSONObject("source")
            val targetBitratePresent = actionPayload?.has("target_bitrate_kbps") == true
            val targetBitrateTyped = strictIntOrNull(actionPayload, "target_bitrate_kbps") != null
            val actionSessionGeneration = strictLong(actionPayload, "session_generation")
            val actionControllerRevision = strictLong(actionPayload, "controller_revision")
            val actionEvidenceRevision = strictLong(actionPayload, "evidence_revision")
            val actionContractTyped = safeAction != null &&
                safeAction.opt("id") is String &&
                safeAction.opt("capability") is String &&
                safeAction.opt("kind") is String &&
                safeAction.opt("endpoint") is String &&
                safeAction.opt("method") is String &&
                safeAction.opt("destructive") is Boolean &&
                safeAction.opt("requires_confirmation") is Boolean &&
                safeAction.opt("requires_owner") is Boolean &&
                safeAction.opt("allowed_in_viewer_mode") is Boolean &&
                safeAction.opt("owner_tuning_allowed") is Boolean &&
                safeAction.opt("paired_endpoint") is String &&
                actionPayload?.opt("action_id") is String &&
                actionPayload.opt("source_result_id") is String &&
                actionPayload.opt("app_session_id") is String &&
                actionPayload.opt("session_generation") is Number &&
                actionVerification?.opt("mode") is String &&
                actionVerification.opt("endpoint") is String &&
                strictIntOrNull(actionVerification, "delay_seconds") != null &&
                actionUndo?.opt("supported") is Boolean &&
                actionUndo.opt("endpoint") is String &&
                actionUndo.opt("paired_endpoint") is String
            val tryFirst = listOfNotNull(
                    recommendation?.optString("body", "")?.takeIf { it.isNotBlank() },
                    recommendation?.optString("next_step_label", "")?.takeIf { it.isNotBlank() },
                    safeAction?.optString("label", "")?.takeIf { it.isNotBlank() }
                ).takeIf { it.isNotEmpty() }
                ?: parseStringArray(health?.optJSONArray("recommendations"))
            val confidence = doctor?.optJSONObject("confidence")?.optString("level", "")?.takeIf { it.isNotBlank() }
                ?: doctor?.optString("confidence", "")?.takeIf { it.isNotBlank() && !it.startsWith("{") }
                ?: if (doctor != null) "deterministic" else if (primaryIssue.isNotBlank() || likelyCause.isNotBlank()) "fallback" else ""
            val aiExplanation = PolarisSessionStatus.DoctorStatus.AiExplanation(
                available = explanation != null,
                likelyCause = strictString(explanation, "likely_cause"),
                evidence = parseStringArray(explanation?.optJSONArray("evidence")),
                tryFirst = parseStringArray(explanation?.optJSONArray("try_first")),
                confidence = strictString(explanation, "confidence"),
                advancedDetail = strictString(explanation, "advanced_detail"),
                sourceKind = strictString(explanationSource, "kind"),
                sourceMode = strictString(explanationSource, "mode"),
                informational = strictBoolean(explanationSource, "informational")
            )
            return PolarisSessionStatus.DoctorStatus(
                available = doctor != null,
                version = doctorVersion,
                resultId = doctorResultId,
                status = strictString(doctor, "status"),
                severity = strictString(doctor, "severity"),
                trafficLight = strictString(doctor, "traffic_light"),
                classification = classifyDoctorIssue(primaryIssue),
                likelyCause = likelyCause,
                evidence = evidence,
                evidenceItems = evidenceItems,
                tryFirst = tryFirst,
                confidence = confidence,
                advancedDetail = doctor?.optJSONObject("advanced_evidence")?.optString("summary", "")
                    ?: "",
                primaryIssue = primaryIssue,
                actionId = strictString(safeAction, "id"),
                actionLabel = strictString(safeAction, "label"),
                actionCapability = strictString(safeAction, "capability"),
                actionKind = strictString(safeAction, "kind"),
                actionEndpoint = strictString(safeAction, "endpoint"),
                actionMethod = strictString(safeAction, "method"),
                actionPayloadId = strictString(actionPayload, "action_id"),
                actionSourceResultId = strictString(actionPayload, "source_result_id"),
                actionContractTyped = actionContractTyped,
                actionAppUuid = strictString(actionPayload, "app_uuid"),
                actionAppSessionId = strictString(actionPayload, "app_session_id"),
                actionSessionGeneration = actionSessionGeneration,
                actionControllerRevision = actionControllerRevision,
                actionEvidenceRevision = actionEvidenceRevision,
                targetBitrateKbps = strictInt(actionPayload, "target_bitrate_kbps"),
                targetBitratePresent = targetBitratePresent,
                targetBitrateTyped = targetBitrateTyped,
                actionGoalSource = strictString(actionPayload, "goal_source"),
                actionGoalSourcePresent = actionPayload?.has("goal_source") == true,
                actionGoalSourceTyped = actionPayload?.opt("goal_source") is String,
                verificationDelaySeconds = strictInt(actionVerification, "delay_seconds"),
                undoSupported = strictBoolean(actionUndo, "supported"),
                undoEndpoint = strictString(actionUndo, "endpoint"),
                requiresConfirmation = strictBoolean(safeAction, "requires_confirmation"),
                requiresOwner = strictBoolean(safeAction, "requires_owner"),
                allowedInViewerMode = strictBoolean(safeAction, "allowed_in_viewer_mode"),
                destructive = strictBoolean(safeAction, "destructive"),
                ownerTuningAllowed = strictBoolean(safeAction, "owner_tuning_allowed"),
                pairedEndpoint = strictString(safeAction, "paired_endpoint"),
                undoPairedEndpoint = strictString(actionUndo, "paired_endpoint"),
                verificationMode = strictString(actionVerification, "mode"),
                verificationEndpoint = strictString(actionVerification, "endpoint"),
                packetLossPct = evidenceItems.firstOrNull { it.id == "packet_loss" }?.value,
                latencyMs = evidenceItems.firstOrNull { it.id == "latency" }?.value,
                destructiveActionAllowed = false,
                explanationSourceKind = aiExplanation.sourceKind,
                explanationSourceMode = aiExplanation.sourceMode,
                explanationInformational = aiExplanation.informational,
                aiExplanation = aiExplanation
            )
        }

        private fun parseDoctorEvidenceItems(
            doctor: JSONObject?
        ): List<PolarisSessionStatus.DoctorStatus.EvidenceItem> {
            val array = doctor?.optJSONArray("evidence") ?: return emptyList()
            return (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                PolarisSessionStatus.DoctorStatus.EvidenceItem(
                    id = strictString(item, "id"),
                    status = strictString(item, "status"),
                    source = strictString(item, "source"),
                    value = strictDouble(item, "value"),
                    detail = strictString(item, "detail"),
                    valueValid = item.has("value") && (item.isNull("value") || strictDouble(item, "value") != null)
                )
            }
        }

        private fun parseDoctorEvidence(doctor: JSONObject?): List<String> {
            val array = doctor?.optJSONArray("evidence") ?: return emptyList()
            return (0 until array.length()).mapNotNull { index ->
                val value = array.opt(index)
                when (value) {
                    is JSONObject -> value.optString("detail", value.optString("value", "")).takeIf { it.isNotBlank() }
                    is String -> value.takeIf { it.isNotBlank() }
                    else -> null
                }
            }
        }

        private fun classifyDoctorIssue(issue: String): String {
            val normalized = issue.lowercase()
            return when {
                normalized.isBlank() || normalized == "none" -> "UNKNOWN"
                normalized == "network_observation" || normalized == "control_channel_observation" -> "UNKNOWN"
                normalized.contains("network") || normalized.contains("packet") || normalized.contains("jitter") || normalized.contains("latency") -> "NET"
                normalized.contains("client") || normalized.contains("decoder") || normalized.contains("presentation") || normalized.contains("refresh") -> "CLIENT"
                else -> "HOST"
            }
        }

        @JvmStatic
        internal fun parseDoctorActionResponse(json: JSONObject): PolarisDoctorActionResult {
            val verification = json.optJSONObject("verification")
            val undo = json.optJSONObject("undo")
            val evidence = json.optJSONObject("evidence")
            val undoAvailable = undo?.let { value ->
                if (!value.has("available") || value.isNull("available")) {
                    null
                } else {
                    value.opt("available") as? Boolean
                }
            }
            val rawVerificationActionId = strictString(verification, "action_id")
            val verificationActionId = rawVerificationActionId.takeIf {
                it == "verify" || it == "verify_recovery_profile_next_launch"
            }.orEmpty()
            val verificationDelay = strictInt(verification, "delay_seconds")
                .takeIf { verificationActionId.isNotBlank() && it > 0 }
                ?: 0
            val rawUndoActionId = strictString(undo, "action_id")
            val undoActionId = rawUndoActionId.takeIf {
                it == "undo" || it == "undo_recovery_profile_next_launch"
            }.orEmpty()
            val safeUndoAvailable = undoAvailable?.let { available ->
                available && undoActionId.isNotBlank()
            }
            return PolarisDoctorActionResult(
                status = strictBoolean(json, "status"),
                changed = strictBoolean(json, "changed"),
                changedContractValid = json.has("changed") && json.opt("changed") is Boolean,
                state = strictString(json, "state"),
                message = strictString(json, "message"),
                error = strictString(json, "error"),
                runId = strictString(json, "run_id"),
                requestId = strictString(json, "request_id"),
                recoveryState = strictString(json, "recovery_state").ifBlank { strictString(json, "state") },
                appUuid = strictString(json, "app_uuid"),
                appSessionId = strictString(json, "app_session_id"),
                sessionGeneration = strictLong(json, "session_generation"),
                scopeContractValid = json.opt("app_session_id") is String &&
                    json.opt("session_generation") is Number &&
                    strictString(json, "app_session_id").isNotBlank() &&
                    strictLong(json, "session_generation") > 0L,
                expiresAt = strictLong(json, "expires_at"),
                safeProfile = parseRecoverySafeProfile(json.optJSONObject("safe_profile")),
                verificationDelaySeconds = verificationDelay,
                verificationActionId = verificationActionId,
                undoAvailable = safeUndoAvailable,
                undoActionId = if (safeUndoAvailable == true) undoActionId else "",
                evidencePacketLossPct = strictDouble(evidence, "packet_loss_pct"),
                evidenceLatencyMs = strictDouble(evidence, "latency_ms")
            )
        }

        @JvmStatic
        internal fun parseDoctorActionHttpResponse(
            statusCode: Int,
            responseBody: String,
            actionId: String,
            requestedRunId: String,
            requestedRequestId: String = "",
            requestedAppSessionId: String = "",
            requestedSessionGeneration: Long = 0L
        ): PolarisDoctorActionResult {
            val responseJson = runCatching {
                JSONObject(responseBody.ifBlank { "{}" })
            }.getOrNull()
            val parsed = responseJson?.let { json ->
                runCatching { parseDoctorActionResponse(json) }.getOrNull()
            }
            val terminalUndoExplicitlyUnavailable = responseJson
                ?.optJSONObject("undo")
                ?.let { undo ->
                    undo.opt("available") is Boolean && undo.opt("available") == false &&
                        (!undo.has("action_id") ||
                            (undo.opt("action_id") is String &&
                                strictString(undo, "action_id").isBlank()))
                } == true
            val terminalUndoContractValid = parsed?.state !in setOf(
                "undone", "superseded", "rolled_back", "rollback_unconfirmed"
            ) || terminalUndoExplicitlyUnavailable
            if (statusCode == 200 && parsed != null && doctorActionResponseMatchesRequest(
                    actionId = actionId,
                    requestedRunId = requestedRunId,
                    requestedRequestId = requestedRequestId,
                    requestedAppSessionId = requestedAppSessionId,
                    requestedSessionGeneration = requestedSessionGeneration,
                    result = parsed
                ) && terminalUndoContractValid) {
                return parsed
            }

            val typedNoChangeRejection = statusCode != 200 &&
                responseJson != null &&
                responseJson.opt("status") is Boolean &&
                responseJson.opt("status") == false &&
                responseJson.opt("changed") is Boolean &&
                responseJson.opt("changed") == false &&
                parsed != null
            val typedRollbackUnconfirmed = statusCode == 409 &&
                responseJson != null &&
                responseJson.opt("status") is Boolean &&
                responseJson.opt("status") == false &&
                responseJson.opt("changed") is Boolean &&
                responseJson.opt("changed") == true &&
                parsed != null &&
                parsed.state == "rollback_unconfirmed" &&
                parsed.runId.startsWith("doctor-run-") &&
                requestedAppSessionId.isNotBlank() && requestedSessionGeneration > 0L &&
                parsed.scopeContractValid &&
                parsed.appSessionId == requestedAppSessionId &&
                parsed.sessionGeneration == requestedSessionGeneration &&
                terminalUndoExplicitlyUnavailable &&
                parsed.undoAvailable == false && parsed.undoActionId.isBlank() &&
                when (actionId) {
                    "lower_bitrate", "restore_quality" ->
                        requestedRunId.isBlank() && requestedRequestId.isNotBlank() &&
                            parsed.requestId == requestedRequestId
                    "verify", "undo" ->
                        requestedRunId.isNotBlank() && parsed.runId == requestedRunId
                    else -> false
                }
            val typedRejection = typedNoChangeRejection || typedRollbackUnconfirmed
            return (parsed ?: PolarisDoctorActionResult(status = false)).copy(
                status = false,
                changedContractValid = typedRejection,
                state = if (typedRollbackUnconfirmed) parsed.state else "",
                message = if (typedRollbackUnconfirmed) parsed.message else "",
                error = when {
                    statusCode == 200 -> "Invalid Doctor action response"
                    typedRejection -> parsed.error.takeIf { it.isNotBlank() }
                        ?: "Doctor action rejected"
                    else -> "Doctor action rejected"
                },
                undoAvailable = false,
                undoActionId = ""
            )
        }

        @JvmStatic
        internal fun doctorActionResponseMatchesRequest(
            actionId: String,
            requestedRunId: String,
            requestedRequestId: String = "",
            requestedAppSessionId: String = "",
            requestedSessionGeneration: Long = 0L,
            result: PolarisDoctorActionResult
        ): Boolean {
            if (!result.status || !result.changedContractValid) return false
            if (requestedAppSessionId.isNotBlank() || requestedSessionGeneration > 0L) {
                if (!result.scopeContractValid ||
                    result.appSessionId != requestedAppSessionId ||
                    result.sessionGeneration != requestedSessionGeneration
                ) {
                    return false
                }
            }
            val runId = result.runId.trim()
            return when (actionId) {
                "recheck_pacing" ->
                    requestedRunId.isBlank() && !result.changed && runId.isBlank() &&
                        result.state == "observed" && result.verificationActionId.isBlank() &&
                        result.undoAvailable != true && result.undoActionId.isBlank()
                "recheck_network" ->
                    requestedRunId.isBlank() && !result.changed && runId.isBlank() &&
                        result.state in setOf("stable", "confirmed_pressure") &&
                        result.verificationActionId.isBlank() &&
                        result.undoAvailable != true && result.undoActionId.isBlank()
                "lower_bitrate", "restore_quality" ->
                    requestedRunId.isBlank() && requestedRequestId.isNotBlank() &&
                        result.requestId == requestedRequestId && runId.isNotBlank() &&
                        runId.startsWith("doctor-run-") && when (result.state) {
                            "applying", "watching" ->
                                result.verificationActionId == "verify" &&
                                    result.verificationDelaySeconds >= 8 &&
                                    result.undoAvailable == true && result.undoActionId == "undo"
                            // A transport timeout can outlive Polaris's host-side
                            // apply/verification watchdog. The idempotency key
                            // still authorizes returning that exact terminal receipt.
                            "rolled_back" -> result.changed &&
                                result.undoAvailable == false && result.undoActionId.isBlank()
                            "superseded" -> !result.changed &&
                                result.undoAvailable == false && result.undoActionId.isBlank()
                            else -> false
                        }
                "verify" ->
                    requestedRunId.isNotBlank() && runId == requestedRunId &&
                        runId.startsWith("doctor-run-") && when (result.state) {
                            "applying" -> result.undoAvailable == true &&
                                result.undoActionId == "undo" &&
                                ((!result.changed &&
                                    result.verificationActionId.isBlank() &&
                                    result.verificationDelaySeconds == 0) ||
                                    (result.changed &&
                                        result.verificationActionId == "verify" &&
                                        result.verificationDelaySeconds >= 8))
                            "watching" -> result.undoAvailable == true &&
                                result.undoActionId == "undo" &&
                                ((result.changed &&
                                    result.verificationActionId == "verify" &&
                                    result.verificationDelaySeconds >= 8) ||
                                    (!result.changed &&
                                        result.verificationActionId.isBlank() &&
                                        result.verificationDelaySeconds == 0))
                            "resolved" -> !result.changed && result.undoAvailable == true &&
                                result.undoActionId == "undo"
                            "rolled_back" -> result.changed && result.undoAvailable == false &&
                                result.undoActionId.isBlank()
                            "superseded" -> !result.changed && result.undoAvailable == false &&
                                result.undoActionId.isBlank()
                            else -> false
                        }
                "undo" ->
                    requestedRunId.isNotBlank() && runId == requestedRunId &&
                        (runId.startsWith("doctor-run-") || runId.startsWith("recovery-run-")) &&
                        when (result.state) {
                            "undone" -> result.changed && result.undoAvailable != true
                            "superseded" -> runId.startsWith("doctor-run-") &&
                                !result.changed && result.undoAvailable == false &&
                                result.undoActionId.isBlank()
                            "rolled_back" -> runId.startsWith("doctor-run-") &&
                                result.changed && result.undoAvailable == false &&
                                result.undoActionId.isBlank()
                            else -> false
                        }
                "undo_recovery_profile_next_launch" ->
                    requestedRunId.startsWith("recovery-run-") && runId == requestedRunId &&
                        result.state == "undone" && result.changed && result.undoAvailable != true
                else -> false
            }
        }

        private fun strictOptionalIdentity(json: JSONObject, key: String): String {
            if (!json.has(key)) return ""
            return json.opt(key) as? String
                ?: throw JSONException("$key must be a string")
        }

        @JvmStatic
        internal fun buildDoctorActionBody(
            actionId: String,
            appSessionId: String,
            sessionGeneration: Long = 0L,
            appUuid: String = "",
            sourceResultId: String = "",
            targetBitrateKbps: Int = 0,
            controllerRevision: Long = 0L,
            evidenceRevision: Long = 0L,
            runId: String = "",
            requestId: String = "",
            confirmed: Boolean = false,
            goalSource: String = ""
        ): JSONObject = JSONObject().apply {
            put("action_id", actionId)
            if (appSessionId.isNotBlank() && sessionGeneration > 0L) {
                put("app_session_id", appSessionId)
                put("session_generation", sessionGeneration)
            }
            if (appUuid.isNotBlank()) put("app_uuid", appUuid)
            if (sourceResultId.isNotBlank()) put("source_result_id", sourceResultId)
            if (targetBitrateKbps > 0) put("target_bitrate_kbps", targetBitrateKbps)
            if (controllerRevision > 0L) put("controller_revision", controllerRevision)
            if (evidenceRevision > 0L) put("evidence_revision", evidenceRevision)
            if (runId.isNotBlank()) put("run_id", runId)
            if (requestId.isNotBlank()) put("request_id", requestId)
            if (confirmed) put("confirmed", true)
            if (goalSource.isNotBlank()) put("goal_source", goalSource)
        }

        @JvmStatic
        internal fun buildLiveMediaTelemetryBody(
            sample: PerfOverlaySample,
            appSessionId: String,
            sessionGeneration: Long,
            targetFps: Double,
            refreshRateHz: Double,
            bitrateKbps: Int,
            topology: String,
            hdr: Boolean,
            frameSubmission: com.papi.nova.binding.video.FrameSubmissionReport? = null,
            frameSubmissionSupported: Boolean = false
        ): JSONObject = LiveMediaTelemetryBody.build(sample, appSessionId, sessionGeneration, targetFps,
            refreshRateHz, bitrateKbps, topology, hdr, frameSubmission, frameSubmissionSupported)

        private fun parseRecoverySafeProfile(json: JSONObject?): PolarisSessionStatus.RecoverySafeProfile =
            PolarisSessionStatus.RecoverySafeProfile(
                streamDisplayMode = json?.optString("stream_display_mode", "") ?: "",
                width = json?.optInt("width", 0) ?: 0,
                height = json?.optInt("height", 0) ?: 0,
                targetFps = json?.optDouble("target_fps", 0.0)?.toFloat() ?: 0f,
                targetBitrateKbps = json?.optInt("target_bitrate_kbps", 0) ?: 0,
                preferredCodec = json?.optString("preferred_codec", "") ?: "",
                hdr = json?.optBoolean("hdr", false) ?: false,
                preservePairedResolution = json?.optBoolean("preserve_paired_resolution", false) ?: false,
                requiresFreshLaunch = json?.optBoolean("requires_fresh_launch", false) ?: false
            )

        private fun parseRecoveryReceipt(json: JSONObject?): PolarisSessionStatus.RecoveryReceipt {
            if (json == null) return PolarisSessionStatus.RecoveryReceipt()
            val undo = json.optJSONObject("undo")
            val verification = json.optJSONObject("verification")
            return PolarisSessionStatus.RecoveryReceipt(
                status = json.optBoolean("status", true),
                state = json.optString("recovery_state", json.optString("state", "none")),
                runId = json.optString("run_id", ""),
                sourceResultId = json.optString("source_result_id", ""),
                appUuid = json.optString("app_uuid", ""),
                expiresAt = json.optLong("expires_at", 0L),
                message = json.optString("message", ""),
                error = json.optString("error", ""),
                safeProfile = parseRecoverySafeProfile(json.optJSONObject("safe_profile")),
                undoSupported = undo?.optBoolean("supported", false) ?: false,
                undoAvailable = undo?.optBoolean("available", false) ?: false,
                undoActionId = undo?.optString("action_id", "") ?: "",
                verificationActionId = verification?.optString("action_id", "") ?: "",
                deprecated = json.optBoolean("deprecated", false),
                applicable = json.optBoolean("applicable", true),
                cancellable = json.optBoolean("cancellable", false),
                reasonCode = json.optString("reason_code", "")
            )
        }

        private fun parseRecoveryRecords(json: org.json.JSONArray?): List<PolarisSessionStatus.RecoveryReceipt> =
            if (json == null) emptyList() else (0 until json.length()).mapNotNull { index ->
                json.optJSONObject(index)?.let(::parseRecoveryReceipt)
            }

        @JvmStatic
        fun parseSessionStatusResponse(json: JSONObject): PolarisSessionStatus {
            val controls = json.optJSONObject("controls")
            val tuning = json.optJSONObject("tuning")
            val displayMode = json.optJSONObject("display_mode")
            val streamPolicy = json.optJSONObject("stream_policy")
            val presentationPolicy = streamPolicy?.optJSONObject("presentation_policy")
            val clientSettings = json.optJSONObject("client_settings")
            val syncStatus = json.optJSONObject("sync_status")
                ?: clientSettings?.optJSONObject("sync_status")
            val clientPresentationField = syncStatus
                ?.optJSONObject("fields")
                ?.optJSONObject("client_presentation")
            val clientPresentationEffective = clientPresentationField?.optJSONObject("effective")
                ?: clientSettings?.optJSONObject("effective")?.optJSONObject("client_presentation")
            val clientPresentationDesired = clientPresentationField?.optJSONObject("desired")
                ?: presentationPolicy
            val desiredSettings = clientSettings?.optJSONObject("desired")
            val effectiveSettings = clientSettings?.optJSONObject("effective")
            val appliedSettings = syncStatus?.optJSONObject("applied_stream_settings")
                ?: effectiveSettings?.optJSONObject("applied_stream_settings")
            val capture = json.optJSONObject("capture")
            val encoder = json.optJSONObject("encoder")
            val encoderSelection = encoder?.optJSONObject(PolarisV1.SessionEncoder.SELECTION)
            val health = json.optJSONObject("health")
            val doctor = json.optJSONObject("doctor") ?: health?.optJSONObject("doctor")
            val aiDoctor = json.optJSONObject("ai_doctor_explanation")
                ?: json.optJSONObject("doctor_ai_explanation")
                ?: json.optJSONObject("ai_explanation")
            val autoQuality = json.optJSONObject("auto_quality")
                ?: health?.optJSONObject("recovery_policy")
            val profileState = json.optJSONObject("profile_state")
            val linuxGpuProfile = json.optJSONObject("linux_gpu_profile")
                ?: streamPolicy?.optJSONObject("linux_gpu_profile")
            val recovery = parseRecoveryReceipt(json.optJSONObject("recovery"))
            val recoveryRecords = parseRecoveryRecords(json.optJSONArray("recovery_records"))
            val rawClientRole = json.opt("client_role")
            val clientRole = (rawClientRole as? String)?.lowercase().orEmpty()
            val clientRoleContractValid = json.has("client_role") &&
                clientRole in setOf("none", "owner", "viewer")
            val rawOwnedByClient = json.opt("owned_by_client")
            val ownedByClientContractValid = json.has("owned_by_client") &&
                rawOwnedByClient is Boolean
            val rawHostTuningAllowed = controls?.opt("host_tuning_allowed")
            val hostTuningContractValid = controls != null &&
                controls.has("host_tuning_allowed") &&
                rawHostTuningAllowed is Boolean
            val authorityContractValid = clientRoleContractValid &&
                ownedByClientContractValid && hostTuningContractValid
            val sessionGeneration = strictOptionalNonNegativeLong(json, "session_generation")

            return PolarisSessionStatus(
                doctorAiExplanationRequest = DoctorAiWire.descriptor(doctor?.optJSONObject("ai_explanation_request")),
                doctorAiScopeTyped = json.opt("streaming_active") is Boolean &&
                    json.opt("shutdown_requested") is Boolean && json.opt("app_session_id") is String &&
                    DoctorAiWire.integer(json.opt("session_generation")) != null &&
                    DoctorAiWire.integer(json.opt("viewer_count")) != null,
                pyrowaveBitrate = PolarisPyrowaveAdvice.parse(json.optJSONObject("pyrowave_bitrate")),
                bitrateUnits = PolarisBitrateUnits.parse(json.optJSONObject("bitrate_units")),
                state = json.optString("state", "unknown"),
                streamingActive = json.optBoolean("streaming_active", false),
                shutdownRequested = json.optBoolean("shutdown_requested", false),
                game = json.optString("game", ""),
                gameId = json.optInt("game_id", 0),
                gameUuid = strictOptionalIdentity(json, "game_uuid"),
                sessionToken = strictOptionalIdentity(json, "session_token"),
                frameSubmissionLaunchNonce = com.papi.nova.nvstream.FrameSubmissionLaunchIdentity
                    .parseNonce(json.opt("frame_submission_launch_nonce")).orEmpty(),
                frameSubmissionScopeTyped = json.opt("streaming_active") is Boolean &&
                    json.opt("shutdown_requested") is Boolean && json.opt("owner_unique_id") is String,
                appSessionId = strictOptionalIdentity(json, "app_session_id"),
                appSessionIdPresent = json.has("app_session_id"),
                sessionGeneration = sessionGeneration,
                ownerUniqueId = json.optString("owner_unique_id", ""),
                ownerDeviceName = json.optString("owner_device_name", ""),
                clientRole = clientRole.takeIf { clientRoleContractValid } ?: "none",
                viewerCount = json.optInt("viewer_count", 0),
                ownedByClient = rawOwnedByClient as? Boolean ?: false,
                authorityContractValid = authorityContractValid,
                cagePid = json.optInt("cage_pid", 0),
                screenLocked = json.optBoolean("screen_locked", false),
                cursorVisible = json.optBoolean("cursor_visible", false),
                dynamicRange = json.optInt("dynamic_range", 0),
                liveTuning = LiveTuningStatus.parse(json.optJSONObject("live_tuning")),
                liveTuningPresent = json.has("live_tuning"),
                liveTuningUnavailable = json.opt("source") == com.papi.nova.manager.WorkerLaunchContract.SOURCE &&
                    json.has("live_tuning") && json.isNull("live_tuning"),
                vrr = PolarisSessionVrr.reading(json.opt("vrr")),
                adaptiveBitrateEnabled = json.optBoolean("adaptive_bitrate_enabled", false),
                adaptiveTargetBitrateKbps = json.optInt("adaptive_target_bitrate_kbps", 0),
                aiAutoQualityEnabled = json.optBoolean(
                    "ai_auto_quality_enabled",
                    json.optBoolean("ai_optimizer_enabled", false) ||
                        json.optBoolean("adaptive_bitrate_enabled", false)
                ),
                aiOptimizerEnabled = json.optBoolean("ai_optimizer_enabled", false),
                mangohudConfigured = json.optBoolean("mangohud_configured", false),
                controls = PolarisSessionStatus.ControlsStatus(
                    hostTuningAllowed = rawHostTuningAllowed as? Boolean,
                    quitAllowed = strictBoolean(controls, "quit_allowed"),
                    shutdownInProgress = strictBoolean(controls, "shutdown_in_progress"),
                    clientCommandsEnabled = strictBoolean(controls, "client_commands_enabled"),
                    deviceCommandsEnabled = strictBoolean(controls, "device_commands_enabled")
                ),
                tuning = PolarisSessionStatus.TuningStatus(
                    adaptiveBitrateEnabled = tuning?.optBoolean("adaptive_bitrate_enabled", false)
                        ?: json.optBoolean("adaptive_bitrate_enabled", false),
                    adaptiveTargetBitrateKbps = tuning?.optInt("adaptive_target_bitrate_kbps", 0)
                        ?: json.optInt("adaptive_target_bitrate_kbps", 0),
                    adaptiveBaseBitrateKbps = tuning?.optInt("adaptive_base_bitrate_kbps", 0) ?: 0,
                    adaptiveMinBitrateKbps = tuning?.optInt("adaptive_min_bitrate_kbps", 0) ?: 0,
                    adaptiveMaxBitrateKbps = tuning?.optInt("adaptive_max_bitrate_kbps", 0) ?: 0,
                    adaptiveBitrateState = tuning?.optString("adaptive_bitrate_state", "")
                        ?: json.optString("adaptive_bitrate_state", ""),
                    adaptiveBitrateReason = tuning?.optString("adaptive_bitrate_reason", "")
                        ?: json.optString("adaptive_bitrate_reason", ""),
                    aiAutoQualityEnabled = tuning?.optBoolean(
                        "ai_auto_quality_enabled",
                        json.optBoolean("ai_auto_quality_enabled",
                            json.optBoolean("ai_optimizer_enabled", false) ||
                                json.optBoolean("adaptive_bitrate_enabled", false))
                    ) ?: json.optBoolean(
                        "ai_auto_quality_enabled",
                        json.optBoolean("ai_optimizer_enabled", false) ||
                            json.optBoolean("adaptive_bitrate_enabled", false)
                    ),
                    aiOptimizerEnabled = tuning?.optBoolean("ai_optimizer_enabled", false)
                        ?: json.optBoolean("ai_optimizer_enabled", false),
                    mangohudConfigured = tuning?.optBoolean("mangohud_configured", false)
                        ?: json.optBoolean("mangohud_configured", false)
                ),
                displayMode = PolarisSessionStatus.DisplayModeStatus(
                    label = displayMode?.optString("label", "") ?: "",
                    selection = displayMode?.optString("selection", "") ?: "",
                    requested = displayMode?.optString("requested", "") ?: "",
                    explicitChoice = displayMode?.optBoolean("explicit_choice", false) ?: false,
                    virtualDisplay = displayMode?.optBoolean("virtual_display", false) ?: false,
                    requestedHeadless = displayMode?.optBoolean("requested_headless", false) ?: false,
                    effectiveHeadless = displayMode?.optBoolean("effective_headless", false) ?: false,
                    gpuNativeOverrideActive = displayMode?.optBoolean("gpu_native_override_active", false) ?: false,
                    mirrorDesktop = strictBoolean(displayMode, "mirror_desktop"),
                    forcePrivateAfterSteamClose = strictBoolean(displayMode, "force_private_after_steam_close"),
                    warning = displayMode?.optString("warning", "") ?: ""
                ),
                presentationPolicy = PolarisSessionStatus.PresentationPolicy(
                    version = presentationPolicy?.optInt("version", 0) ?: 0,
                    targetRefreshRateHz = presentationPolicy?.optDouble("target_refresh_rate_hz", 0.0) ?: 0.0,
                    refreshRatePolicy = presentationPolicy?.optString("refresh_rate_policy", "") ?: "",
                    allowDisplayModeChange = presentationPolicy?.optBoolean("allow_display_mode_change", false) ?: false,
                    internalDisplayOnly = presentationPolicy?.optBoolean("internal_display_only", true) ?: true,
                    reason = presentationPolicy?.optString("reason", "") ?: ""
                ),
                clientPresentation = PolarisSessionStatus.ClientPresentationStatus(
                    status = clientPresentationField?.optString("status", "")
                        ?: clientPresentationEffective?.optString("status", "")
                        ?: "",
                    appliedRefreshRateHz = clientPresentationEffective?.optDouble("applied_refresh_rate_hz", 0.0) ?: 0.0,
                    targetRefreshRateHz = (clientPresentationEffective?.optDouble("target_refresh_rate_hz", 0.0) ?: 0.0)
                        .takeIf { it > 0.0 }
                        ?: clientPresentationDesired?.optDouble("target_refresh_rate_hz", 0.0)
                        ?: 0.0,
                    refreshRatePolicy = clientPresentationEffective?.optString("refresh_rate_policy", "")
                        ?.takeIf { it.isNotBlank() }
                        ?: clientPresentationDesired?.optString("refresh_rate_policy", "")
                        ?: "",
                    displayMode = clientPresentationEffective?.optString("display_mode", "") ?: "",
                    decoder = clientPresentationEffective?.optString("decoder", "") ?: "",
                    framePacingState = clientPresentationEffective?.optString("frame_pacing_state", "") ?: "",
                    reason = clientPresentationEffective?.optString("reason", "")
                        ?: clientPresentationField?.optString("message", "")
                        ?: ""
                ),
                syncStatus = PolarisSessionStatus.SyncStatus(
                    available = syncStatus?.optBoolean("available", false) ?: false,
                    version = syncStatus?.optInt("version", 0) ?: 0,
                    state = syncStatus?.optString("state", "") ?: "",
                    legacyState = syncStatus?.optString("legacy_state", "") ?: "",
                    message = syncStatus?.optString("message", "") ?: "",
                    sourceOfTruth = syncStatus?.optString("source_of_truth", "") ?: "",
                    syncMode = syncStatus?.optString("sync_mode", desiredSettings?.optString("sync_mode", "") ?: "") ?: "",
                    manualOverride = syncStatus?.optBoolean("manual_override", desiredSettings?.optBoolean("manual_override", false) ?: false)
                        ?: false,
                    desired = parseSyncValues(desiredSettings),
                    effective = parseSyncValues(effectiveSettings),
                    applied = parseSyncValues(appliedSettings)
                ),
                capture = PolarisSessionStatus.CaptureStatus(
                    backend = capture?.optString(PolarisV1.SessionCapture.BACKEND, "") ?: "",
                    resolution = capture?.optString(PolarisV1.SessionCapture.RESOLUTION, "") ?: "",
                    path = capture?.optString(PolarisV1.SessionCapture.PATH, json.optString("capture_path", ""))
                        ?: json.optString("capture_path", ""),
                    reason = capture?.optString(PolarisV1.SessionCapture.REASON, json.optString("capture_path_reason", ""))
                        ?: json.optString("capture_path_reason", ""),
                    transport = capture?.optString(PolarisV1.SessionCapture.TRANSPORT, "") ?: "",
                    residency = capture?.optString(PolarisV1.SessionCapture.RESIDENCY, "") ?: "",
                    format = capture?.optString(PolarisV1.SessionCapture.FORMAT, "") ?: ""
                ),
                encoder = PolarisSessionStatus.EncoderStatus(
                    codec = encoder?.optString(PolarisV1.SessionEncoder.CODEC, "") ?: "",
                    bitrateKbps = encoder?.optInt(PolarisV1.SessionEncoder.BITRATE_KBPS, 0) ?: 0,
                    fps = encoder?.optDouble(PolarisV1.SessionEncoder.FPS, 0.0) ?: 0.0,
                    requestedClientFps = encoder?.optDouble(PolarisV1.SessionEncoder.REQUESTED_CLIENT_FPS, 0.0) ?: 0.0,
                    sessionTargetFps = encoder?.optDouble(PolarisV1.SessionEncoder.SESSION_TARGET_FPS, 0.0) ?: 0.0,
                    encodeTargetFps = encoder?.optDouble(PolarisV1.SessionEncoder.ENCODE_TARGET_FPS, 0.0) ?: 0.0,
                    pacingPolicy = encoder?.optString(PolarisV1.SessionEncoder.PACING_POLICY, "") ?: "",
                    optimizationSource = encoder?.optString(PolarisV1.SessionEncoder.OPTIMIZATION_SOURCE, "") ?: "",
                    optimizationConfidence = encoder?.optString(PolarisV1.SessionEncoder.OPTIMIZATION_CONFIDENCE, "") ?: "",
                    optimizationCacheStatus = encoder?.optString(PolarisV1.SessionEncoder.OPTIMIZATION_CACHE_STATUS, "") ?: "",
                    optimizationReasoning = encoder?.optString(PolarisV1.SessionEncoder.OPTIMIZATION_REASONING, "") ?: "",
                    optimizationNormalizationReason = encoder?.optString(PolarisV1.SessionEncoder.OPTIMIZATION_NORMALIZATION_REASON, "") ?: "",
                    recommendationVersion = encoder?.optInt(PolarisV1.SessionEncoder.RECOMMENDATION_VERSION, 0) ?: 0,
                    targetDevice = encoder?.optString(PolarisV1.SessionEncoder.TARGET_DEVICE, "") ?: "",
                    targetResidency = encoder?.optString(PolarisV1.SessionEncoder.TARGET_RESIDENCY, "") ?: "",
                    targetFormat = encoder?.optString(PolarisV1.SessionEncoder.TARGET_FORMAT, "") ?: "",
                    activeBackend = strictString(encoder, PolarisV1.SessionEncoder.ACTIVE_BACKEND),
                    selection = PolarisSessionStatus.EncoderSelectionStatus(
                        mode = strictString(encoderSelection, PolarisV1.SessionEncoderSelection.MODE),
                        gpuDriver = strictString(encoderSelection, PolarisV1.SessionEncoderSelection.GPU_DRIVER),
                        policy = strictString(encoderSelection, PolarisV1.SessionEncoderSelection.POLICY),
                        preferredEncoder = strictString(encoderSelection, PolarisV1.SessionEncoderSelection.PREFERRED_ENCODER),
                        fallbackEncoder = strictString(encoderSelection, PolarisV1.SessionEncoderSelection.FALLBACK_ENCODER),
                        selectedEncoder = strictString(encoderSelection, PolarisV1.SessionEncoderSelection.SELECTED_ENCODER),
                        exactLiveProbeRequired = strictBoolean(encoderSelection, PolarisV1.SessionEncoderSelection.EXACT_LIVE_PROBE_REQUIRED),
                        fallbackUsed = strictBoolean(encoderSelection, PolarisV1.SessionEncoderSelection.FALLBACK_USED),
                        reason = strictString(encoderSelection, PolarisV1.SessionEncoderSelection.REASON)
                    )
                ),
                linuxGpuProfile = parseLinuxGpuProfile(linuxGpuProfile),
                autoQuality = parseAutoQualityPolicy(autoQuality),
                profileState = parseProfileState(profileState),
                health = PolarisSessionStatus.HealthStatus(
                    autoMode = health?.optBoolean("auto_mode", false) ?: false,
                    limitingFactor = health?.optString("limiting_factor", "") ?: "",
                    autoAction = health?.optString("auto_action", "") ?: "",
                    grade = health?.optString("grade", "") ?: "",
                    summary = health?.optString("summary", "") ?: "",
                    primaryIssue = health?.optString("primary_issue", "") ?: "",
                    issues = parseStringArray(health?.optJSONArray("issues")),
                    recommendations = parseStringArray(health?.optJSONArray("recommendations")),
                    safeBitrateKbps = health?.optInt("safe_bitrate_kbps", 0) ?: 0,
                    safeCodec = health?.optString("safe_codec", "") ?: "",
                    safeDisplayMode = health?.optString("safe_display_mode", "") ?: "",
                    safeTargetFps = health?.optDouble("safe_target_fps", 0.0) ?: 0.0,
                    safeHdr = if (health?.has("safe_hdr") == true) health.optBoolean("safe_hdr") else null,
                    decoderRisk = health?.optString("decoder_risk", "") ?: "",
                    hdrRisk = health?.optString("hdr_risk", "") ?: "",
                    hdrEffectiveMode = health?.optString("hdr_effective_mode", "") ?: "",
                    hdrDowngradeReason = health?.optString("hdr_downgrade_reason", "") ?: "",
                    hdrDowngradeMessage = health?.optString("hdr_downgrade_message", "") ?: "",
                    hdrSource = health?.optString("hdr_source", "") ?: "",
                    networkRisk = health?.optString("network_risk", "") ?: "",
                    hostRenderLimited = health?.optBoolean("host_render_limited", false) ?: false,
                    renderFpsGap = health?.optDouble("render_fps_gap", 0.0) ?: 0.0,
                    recoveryProfile = health?.optString("recovery_profile", "") ?: "",
                    relaunchRecommended = health?.optBoolean("relaunch_recommended", false) ?: false
                ),
                doctor = parseDoctorStatus(doctor, health, aiDoctor),
                recovery = recovery,
                recoveryRecords = recoveryRecords
            )
        }
    }

	init {
		val cryptoProvider = PlatformBinding.getCryptoProvider(context)
		client = try {
			createClientWithCryptoProvider(cryptoProvider).also {
				LimeLog.info(
					"Nova: Polaris API TLS ready host=$serverAddress port=$resolvedHttpsPort " +
						"pinned=${pinnedServerCert != null}"
				)
			}
		} catch (e: Exception) {
			LimeLog.warning("Nova: Failed to initialize Polaris API TLS client: ${errorMessage(e)}")
			createBasicClient()
		}
    }

    private fun createClientWithCryptoProvider(cryptoProvider: LimelightCryptoProvider): OkHttpClient {
        val keyManager = object : X509KeyManager {
            override fun chooseClientAlias(keyType: Array<String>?, issuers: Array<Principal>?, socket: Socket?): String =
                CLIENT_CERT_ALIAS

            override fun chooseServerAlias(keyType: String?, issuers: Array<Principal>?, socket: Socket?): String? = null

            override fun getCertificateChain(alias: String?): Array<X509Certificate> =
                arrayOf(cryptoProvider.clientCertificate)

            override fun getClientAliases(keyType: String?, issuers: Array<Principal>?): Array<String>? = null

            override fun getPrivateKey(alias: String?): PrivateKey =
                cryptoProvider.clientPrivateKey

            override fun getServerAliases(keyType: String?, issuers: Array<Principal>?): Array<String>? = null
        }

        val trustManager = createPinnedServerTrustManager()
        apiKeyManager = keyManager
        apiTrustManager = trustManager
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(arrayOf<KeyManager>(keyManager), arrayOf<TrustManager>(trustManager), SecureRandom())
        }

        return OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier { hostname, session ->
                isPinnedServerCertificate(session) ||
                    HttpsURLConnection.getDefaultHostnameVerifier().verify(hostname, session)
            }
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .protocols(listOf(Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private fun createPinnedServerTrustManager(): X509TrustManager {
        val defaultTrustManager = getDefaultTrustManager()

        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                throw IllegalStateException("Should never be called")
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                try {
                    defaultTrustManager.checkServerTrusted(chain, authType)
                } catch (e: CertificateException) {
                    if (pinnedServerCert != null && chain.size == 1 && chain[0] == pinnedServerCert) {
                        return
                    }
                    throw e
                }
            }

			override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
		}
	}

    private fun getDefaultTrustManager(): X509TrustManager {
        val trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(null as KeyStore?)
        }

        return trustManagerFactory.trustManagers
            .filterIsInstance<X509TrustManager>()
            .firstOrNull()
            ?: throw IllegalStateException("No X509 trust manager found")
    }

    private fun isPinnedServerCertificate(session: SSLSession): Boolean {
        val pinnedCert = pinnedServerCert ?: return false
        return try {
            session.peerCertificates.size == 1 && session.peerCertificates[0] == pinnedCert
        } catch (_: SSLPeerUnverifiedException) {
            false
        }
    }

    private fun createBasicClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .protocols(listOf(Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    // Instance-scoped: the key and trust managers are assigned once in init, and re-pairing
    // constructs a new PolarisApiClient, so cached TLS state never outlives the certificate
    // material it was built from. Never cache these at companion/static scope.
    @Volatile
    private var perCallClientCache: OkHttpClient? = null

    private fun buildPerCallClient(): OkHttpClient {
        val keyManager = apiKeyManager
        val trustManager = apiTrustManager
        return if (keyManager == null || trustManager == null) {
            client
        } else {
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(arrayOf<KeyManager>(keyManager), arrayOf<TrustManager>(trustManager), SecureRandom())
            }
            client.newBuilder()
                .sslSocketFactory(sslContext.socketFactory, trustManager)
                .build()
        }
    }

    // The pool must be set explicitly: newBuilder() copies the API path's no-keep-alive pool.
    private val artworkClient: OkHttpClient by lazy {
        buildArtworkHttpClient(clientForCall())
            .newBuilder()
            .connectionPool(ConnectionPool(5, 30, TimeUnit.SECONDS))
            .build()
    }

    private fun clientForCall(): OkHttpClient =
        perCallClientCache ?: synchronized(this) {
            perCallClientCache ?: buildPerCallClient().also { perCallClientCache = it }
        }

    // Dropping the cached client discards its SSLContext and with it any cached TLS
    // sessions, so the next call performs a full handshake instead of offering a
    // resumption the server may refuse.
    private fun resetCallClient() {
        retireDoctorAiRequests()
        synchronized(this) { perCallClientCache = null }
    }

    private fun executeWithTransientRetry(request: Request, beforeDispatch: (() -> Boolean)? = null): okhttp3.Response =
        runWithTransientTlsRetry(onTransient = { resetCallClient() }) {
            if (request.method != "GET" && request.url.encodedPath != "/polaris/v1/support/client-report")
                retireDoctorAiRequests()
            // Recovery authority can be retired while a preceding read or TLS retry is on wire.
            check(beforeDispatch?.invoke() != false) { "Client settings write authority retired" }
            execute(request)
        }

    private fun newNonRetryableCall(request: Request): okhttp3.Call =
        buildNonRetryableHttpClient(clientForCall()).newCall(
            request.newBuilder()
                .header("Connection", "close")
                .build()
        )

    private fun executeNonRetryable(request: Request): okhttp3.Response {
        // A preceding scope recheck can publish a fresh reading: retire again at actual manual dispatch.
        retireDoctorAiRequests()
        return newNonRetryableCall(request).execute()
    }

    private fun executeIdempotentDoctorAction(request: Request): okhttp3.Response = try {
        executeNonRetryable(request)
    } catch (e: IOException) {
        // The host binds request_id to the exact owner/app/generation scope.
        // Repeating this same body can only recover the existing receipt.
        resetCallClient()
        executeNonRetryable(request)
    }

    private fun executeLaunchPolicyGet(request: Request): okhttp3.Response =
        clientForCall().newBuilder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
            .newCall(
                request.newBuilder()
                    .header("Connection", "close")
                    .build()
            )
            .execute()

	private fun execute(request: Request) = clientForCall().newCall(
		request.newBuilder()
			.header("Connection", "close")
			.build()
	).execute()

    private fun executeArtwork(request: Request) = artworkClient.newCall(request).execute()

    private fun executeGetWithRetry(request: Request, attempts: Int = 3): okhttp3.Response {
        var lastError: Exception? = null
        repeat(attempts) { attempt ->
            try {
                return execute(request)
            } catch (e: Exception) {
                lastError = e
                if (e is SSLException) {
                    resetCallClient()
                }
                if (attempt == attempts - 1) {
                    throw e
                }
                Thread.sleep((attempt + 1) * 150L)
            }
        }
        throw lastError ?: IllegalStateException("GET request failed without an exception")
    }

	private fun errorMessage(e: Exception): String {
		val parts = mutableListOf<String>()
		var current: Throwable? = e
		while (current != null && parts.size < 5) {
			val message = current.message?.takeIf { it.isNotBlank() }
				?: current.localizedMessage?.takeIf { it.isNotBlank() }
				?: "no detail"
			parts += "${current.javaClass.simpleName}: $message"
			current = current.cause
		}
		return parts.joinToString(" <- ")
	}

    /**
     * Probe the server for Polaris capabilities.
     * Returns null if the server is not a Polaris server (404) or unreachable.
     */
    /**
     * Post this device's half of a support report to the paired host.
     *
     * The host holds it alongside its own evidence so both halves land in one
     * bundle. A streaming bug needs both, and a user should not have to export
     * from two devices and keep the two matched.
     *
     * @param payload Already-redacted JSON body; see NovaSupportReport.hostPayload.
     * @return true when the host accepted it. A host predating this endpoint
     *         answers 404 and returns false, which is why the caller always has a
     *         share-sheet fallback rather than treating this as the only route.
     */
    fun submitSupportReport(payload: String): Boolean {
        return try {
            val request = Request.Builder()
                .url("$baseUrl/support/client-report")
                .post(okhttp3.RequestBody.create("application/json".toMediaTypeOrNull(), payload))
                .build()
            executeWithTransientRetry(request).use { response ->
                if (response.code != 200) {
                    LimeLog.warning("Nova: host rejected the support report code=${response.code}")
                    return false
                }
                true
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: could not send the support report to the host: ${errorMessage(e)}")
            false
        }
    }

    /**
     * Ask the host to sleep.
     *
     * Never retried. A repeat of a request that may already have landed would
     * sleep a host somebody has since woken up, and the client cannot tell the
     * two apart from a dropped answer.
     */
    fun sleepHost(): PolarisHostSleepResult {
        retireDoctorAiRequests()
        return try {
            val request = Request.Builder().url("$baseUrl/host/sleep")
                .post(okhttp3.RequestBody.create("application/json".toMediaTypeOrNull(), "{}"))
                .build()
            executeNonRetryable(request).use { response ->
                val json = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
                if (response.code == 200 && json?.optBoolean("status", false) == true) {
                    PolarisHostSleepResult(accepted = true)
                } else {
                    // Prefer the host's own sentence. It knows whether this was
                    // polkit, a running stream or a setting nobody turned on.
                    PolarisHostSleepResult(
                        accepted = false,
                        code = json?.optString("code").orEmpty(),
                        message = json?.optString("error").orEmpty(),
                    )
                }
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: host sleep request failed: ${errorMessage(e)}")
            PolarisHostSleepResult(accepted = false, code = "unreachable", message = "")
        }
    }

    fun getDesktopSteam(): PolarisDesktopSteam? = try {
        executeGetWithRetry(Request.Builder().url("$baseUrl/host/steam").build()).use { response ->
            PolarisDesktopSteam.parse(JSONObject(response.body?.string().orEmpty()))
        }
    } catch (_: Exception) { null }

    fun controlDesktopSteam(action: String, revision: String, confirmed: Boolean = false): PolarisDesktopSteam? {
        retireDoctorAiRequests()
        if (action !in setOf("open", "big_picture", "quit") || revision.isBlank()) return null
        return try {
            val body = JSONObject().put("action", action).put("revision", revision).put("confirm_game_quit", confirmed)
            val request = Request.Builder().url("$baseUrl/host/steam/action")
                .post(okhttp3.RequestBody.create("application/json".toMediaTypeOrNull(), body.toString())).build()
            executeNonRetryable(request).use { response ->
                PolarisDesktopSteam.parse(JSONObject(response.body?.string().orEmpty()))
                    ?.let { it.copy(accepted = response.code == 200 && it.accepted) }
            }
        } catch (_: Exception) { null }
    }

    fun getHostPower(): PolarisCapabilities.HostPower? {
        return try {
            val request = Request.Builder().url("$baseUrl/host/power").build()
            executeGetWithRetry(request).use { response ->
                if (response.code != 200) return null
                parseHostPower(JSONObject(response.body?.string() ?: return null))
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: host power probe failed: ${errorMessage(e)}")
            null
        }
    }

    @Volatile private var latestCapabilities: PolarisCapabilities? = null

    fun getCapabilities(): PolarisCapabilities? {
        latestCapabilities = null
        return try {
            val request = Request.Builder().url("$baseUrl/capabilities").build()
            executeGetWithRetry(request).use { response ->
                if (response.code != 200) return null
                parseCapabilitiesResponse(JSONObject(response.body?.string() ?: return null)).also { latestCapabilities = it }
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Capabilities probe failed: ${errorMessage(e)}")
            null
        }
    }

    /**
     * Ask the host how this client's control connection reaches it. Only a host that declares
     * `network_connection_v1` is asked; any other host, a 404 or a failure is a supported unknown.
     * The raw body is kept for [com.papi.nova.network.HostConnectionObservation] and is never
     * logged: it is about a tailnet, and failures log a fixed message without the exception text.
     */
    fun getNetworkConnection(capabilities: PolarisCapabilities?): com.papi.nova.network.HostConnectionObservation {
        fun observation(body: String?, supported: Boolean) = com.papi.nova.network.HostConnectionObservation(
            body = body, supported = supported, receivedAtElapsedMs = android.os.SystemClock.elapsedRealtime(),
        )
        if (capabilities?.features?.networkConnectionV1 != true) return observation(null, supported = false)
        return try {
            val request = Request.Builder().url("$baseUrl/network/connection").build()
            executeGetWithRetry(request).use { response ->
                when (response.code) {
                    200 -> observation(response.body?.let { readBoundedBody(it) }, supported = true)
                    404 -> observation(null, supported = false)
                    else -> observation(null, supported = true)
                }
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: host connection evidence unavailable")
            observation(null, supported = true)
        }
    }

    /** Launch callers run on IO and share the bounded identity probe's host-local result. */
    fun getLaunchCapabilities(): PolarisCapabilities? {
        latestCapabilities?.let { return it }
        return try {
            executeLaunchPolicyGet(Request.Builder().url("$baseUrl/capabilities").build()).use { response ->
                if (response.code != 200) return null
                parseCapabilitiesResponse(JSONObject(response.body?.string() ?: return null))
                    .also { latestCapabilities = it }
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Launch capabilities unavailable: ${errorMessage(e)}")
            null
        }
    }

    /**
     * Resolve host identity for a new launch without publishing process-global
     * feature state. Identity comes from GameStream serverinfo's <state> field,
     * which every reachable host answers the same well-formed way, so a stock
     * host is recognized without depending on how its fork answers an unknown
     * /polaris/v1 route. Sunshine's not-found handler writes a malformed
     * 200-then-404 that some HTTP clients read as a protocol error (#291), so a
     * probe of a Polaris-only route can never be a reliable stock-host signal.
     * A Polaris host is then split into current or legacy by whether it serves
     * the deterministic launch contract. Anything ambiguous is UNKNOWN and must
     * fail closed.
     */
    fun identifyLaunchHost(): PolarisLaunchHostKind {
        latestCapabilities = null
        val state = readServerStateForIdentity()
        return when (launchHostFamilyFromServerState(state)) {
            PolarisServerFamily.UNKNOWN -> PolarisLaunchHostKind.UNKNOWN
            PolarisServerFamily.STOCK -> PolarisLaunchHostKind.NON_POLARIS
            PolarisServerFamily.POLARIS -> probePolarisLaunchContract()
        }
    }

    /**
     * Read the GameStream serverinfo <state> for launch identity. Tries HTTPS
     * with the paired client certificate first, then falls back to plain HTTP
     * the way NvHTTP already does. The fallback triggers whenever a readable
     * state does not come back, not only when the HTTP layer fails: a stock
     * Sunshine host drops the first cold HTTPS connection in a way Android reads
     * as a protocol error, and an unpaired or cert-rejected HTTPS serverinfo
     * answers HTTP 200 with an XML root whose status_code is 401, which is not a
     * readable state either. Its HTTP serverinfo answers cleanly, and the
     * <state> field is the same over either transport. Returns null only when
     * neither transport yields a state, which fails the launch closed.
     */
    private fun readServerStateForIdentity(): String? {
        readServerStateOnce(clientForCall(), "https://$serverAddress:$resolvedHttpsPort/serverinfo", "https")?.let { return it }
        val httpPort = resolvedHttpsPort + GAMESTREAM_HTTP_HTTPS_PORT_OFFSET
        return readServerStateOnce(client, "http://$serverAddress:$httpPort/serverinfo", "http")
    }

    private fun readServerStateOnce(httpClient: OkHttpClient, url: String, transport: String): String? {
        val probeClient = httpClient.newBuilder()
            .connectTimeout(SERVERINFO_IDENTITY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(SERVERINFO_IDENTITY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        val request = Request.Builder().url(url).header("Connection", "close").build()
        return try {
            probeClient.newCall(request).execute().use { response ->
                if (response.code != 200) return null
                val body = response.body?.string() ?: return null
                // getXmlString validates the XML root status_code, so a 401 or
                // malformed serverinfo throws here and the HTTP fallback is tried.
                NvHTTP.getXmlString(body, "state", false)?.takeIf { it.isNotBlank() }
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Launch host identity serverinfo over $transport failed: ${errorMessage(e)}")
            null
        }
    }

    /**
     * The host is known to be Polaris from its serverinfo state; decide whether
     * it serves the deterministic launch contract. A Polaris host answers
     * /polaris/v1/capabilities with clean JSON, so a failure here is a Polaris
     * host that cannot prove the contract, which fails closed.
     */
    private fun probePolarisLaunchContract(): PolarisLaunchHostKind {
        val probeClient = clientForCall().newBuilder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        return try {
            probeClient.newCall(
                Request.Builder()
                    .url("$baseUrl/capabilities")
                    .header("Connection", "close")
                    .build()
            ).execute().use { response ->
                if (response.code != 200) return PolarisLaunchHostKind.UNKNOWN
                val body = response.body?.string() ?: return PolarisLaunchHostKind.UNKNOWN
                val capabilities = runCatching {
                    parseCapabilitiesResponse(JSONObject(body)).also { latestCapabilities = it }
                }.getOrNull() ?: return PolarisLaunchHostKind.UNKNOWN
                // The serverinfo state said Polaris; a capabilities document that
                // does not agree is contradictory, so fail closed rather than
                // trust a foreign body.
                if (!capabilities.server.equals("polaris", ignoreCase = true)) {
                    return PolarisLaunchHostKind.UNKNOWN
                }
                if (supportsDeterministicLaunchContract(capabilities)) {
                    PolarisLaunchHostKind.CURRENT_POLARIS
                } else {
                    PolarisLaunchHostKind.LEGACY_POLARIS
                }
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Polaris launch contract probe failed: ${errorMessage(e)}")
            PolarisLaunchHostKind.UNKNOWN
        }
    }

    /**
     * Query the current session state. Used by ConnectionResilienceManager
     * to determine if the server session is still alive after a stream drop.
     */
    fun getSessionStatus(): PolarisSessionStatus? = synchronized(statusObservationLock) {
        try {
            val request = Request.Builder().url("$baseUrl/session/status").build()
            executeGetWithRetry(request).use { response ->
                if (response.code != 200) return publishStatus(null)
                val json = JSONObject(response.body?.string() ?: return publishStatus(null))
                val port = json.optInt("events_https_port", 0)
                advertisedEventsPort = port.takeIf { it in 1..65535 }
                publishStatusObservation(parseSessionStatusResponse(json), freshRead = true)
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Session status query failed: ${errorMessage(e)}")
            publishStatus(null)
        }
    }

    /** A missing endpoint is the only legacy fallback. Other failures keep actions disabled. */
    fun getSpaces(): PolarisSpaces? {
        val request = Request.Builder().url("$baseUrl/spaces").build()
        executeGetWithRetry(request).use { response ->
            if (response.code == 404) return null
            return readSpaces(response)
        }
    }

    fun getSpaceLibrary(id: String): List<PolarisGame> {
        require(Regex("[A-Za-z0-9_][A-Za-z0-9_-]{0,127}").matches(id))
        val request = Request.Builder().url("$baseUrl/spaces/library?space_id=$id").build()
        executeGetWithRetry(request).use { response ->
            if (response.code != 200) throw IOException("Could not load this Space library.")
            val bytes = response.body?.let { PolarisArtworkDiskCache.readBounded(it.byteStream(), 2 * 1024 * 1024) }
                ?: throw IOException("Empty Space library response.")
            val json = JSONObject(bytes.toString(Charsets.UTF_8))
            if (json.opt(PolarisV1.SpaceLibrary.STATUS) != true || json.optString(PolarisV1.SpaceLibrary.SPACE_ID) != id) throw IOException("Space identity changed.")
            val array = json.getJSONArray(PolarisV1.SpaceLibrary.GAMES)
            if (array.length() > 4097) throw IOException("Space library is too large.")
            val games = (0 until array.length()).map { PolarisGameJsonAdapter.fromJson(array.getJSONObject(it)) }
            if (games.any { it.space?.id != id } || games.map { it.id }.toSet().size != games.size)
                throw IOException("Invalid Space library identities.")
            return games
        }
    }

    /** One paired, token-scoped stop: whether the captured session ended ([endCapturedSession]). */
    internal fun stopCapturedSession(sessionToken: String, confirmWithinMs: Long = STOP_CONFIRM_WITHIN_MS): Boolean =
        endCapturedSession(sessionToken, confirmWithinMs) == PolarisSessionEnd.ENDED

    /**
     * One paired, token-scoped stop. An uncertain result is never replayed or sent to /cancel.
     *
     * A stop with no answer is not taken as a refusal. The host answers nothing while it ends a
     * session (Polaris #644), and its private-app stop can outlast the 10 s read timeout: on the
     * RP6 it took 10.26 s, and Nova said the End failed 0.44 s before the host was idle (#487). So
     * the session status is read again, for at most [confirmWithinMs], before anything is said.
     */
    internal fun endCapturedSession(sessionToken: String, confirmWithinMs: Long = STOP_CONFIRM_WITHIN_MS): PolarisSessionEnd {
        retireDoctorAiRequests()
        if (sessionToken.isBlank() || sessionToken.length > 2048) return PolarisSessionEnd.REFUSED
        val json = okhttp3.RequestBody.create("application/json".toMediaTypeOrNull(),
            JSONObject().put("session_token", sessionToken).toString())
        // retryOnConnectionFailure(false) does not suppress HTTP follow-ups such as
        // 503 Retry-After: 0. This mutation must never be sent a second time.
        val body = object : okhttp3.RequestBody() {
            override fun contentType() = json.contentType()
            override fun contentLength() = json.contentLength()
            override fun writeTo(sink: okio.BufferedSink) = json.writeTo(sink)
            override fun isOneShot() = true
        }
        val request = Request.Builder().url("$baseUrl/session/stop").post(body).build()
        // No response at all, a timeout among them, is the only case read again: any answer counts.
        val response = try {
            executeNonRetryable(request)
        } catch (_: Exception) {
            return confirmAfterUnansweredStop(sessionToken, confirmWithinMs)
        }
        val stopped = runCatching {
            response.use {
                it.code == 200 && it.body?.let { body -> PolarisArtworkDiskCache.readBounded(body.byteStream(), 32 * 1024) }
                    ?.let { bytes -> JSONObject(bytes.toString(Charsets.UTF_8)).opt("status") == true } == true
            }
        }.getOrDefault(false)
        return if (stopped) PolarisSessionEnd.ENDED else PolarisSessionEnd.REFUSED
    }

    /**
     * Reads session status until the captured session is gone or [withinMs] has passed. A read sent
     * while the host is still ending the session waits for it, up to what is left of [withinMs].
     * Reads only: the stop itself is never sent again.
     */
    private fun confirmAfterUnansweredStop(sessionToken: String, withinMs: Long): PolarisSessionEnd {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(withinMs.coerceAtLeast(0))
        var last = PolarisSessionEnd.NO_ANSWER
        while (true) {
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) return last
            val status = readSessionStatusWithin(remaining)
            if (status != null) {
                when (capturedSessionAfterStop(status, sessionToken)) {
                    PolarisCapturedSession.GONE -> return PolarisSessionEnd.ENDED
                    PolarisCapturedSession.CLOSING -> last = PolarisSessionEnd.STILL_CLOSING
                    PolarisCapturedSession.RUNNING -> last = PolarisSessionEnd.STILL_RUNNING
                }
            }
            val pause = minOf(STOP_CONFIRM_POLL_MS, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))
            if (pause > 0) Thread.sleep(pause)
        }
    }

    /** One status read that gives up after [timeoutMs]; null for no usable answer. Publishes nothing. */
    private fun readSessionStatusWithin(timeoutMs: Long): PolarisSessionStatus? = try {
        val request = Request.Builder().url("$baseUrl/session/status").header("Connection", "close").build()
        clientForCall().newBuilder()
            .retryOnConnectionFailure(false)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
            .newCall(request)
            .execute()
            .use { response ->
                if (response.code != 200) null
                else response.body?.string()?.let { parseSessionStatusResponse(JSONObject(it)) }
            }
    } catch (_: Exception) {
        null
    }

    fun getDesktopGames(): List<PolarisGame> = paginateAllGames(100) { offset ->
        getGamesPageOrThrow(limit = 100, offset = offset, environment = "desktop")
    }

    fun selectSpace(id: String, previousId: String): PolarisSpaces {
        retireDoctorAiRequests()
        val body = JSONObject().put("space_id", id).put("previous_space_id", previousId).toString()
        val request = Request.Builder().url("$baseUrl/spaces/select")
            .post(okhttp3.RequestBody.create("application/json".toMediaTypeOrNull(), body)).build()
        // Never automatically replay a choice after an uncertain response.
        executeNonRetryable(request).use { return readSpaces(it) }
    }

    private fun readSpaces(response: okhttp3.Response): PolarisSpaces {
        if (response.code != 200) throw PolarisApiRejectedException(spacesRejection(response))
        val bytes = response.body?.let { PolarisArtworkDiskCache.readBounded(it.byteStream(), 2 * 1024 * 1024) }
            ?: throw IOException("Could not read Space status.")
        return PolarisSpaces.parse(bytes.toString(Charsets.UTF_8)) ?: throw IOException("Could not verify Space status.")
    }

    /**
     * The host's own sentence for a refused Spaces request, when it sent one. Polaris answers
     * a refusal with {status:false, error:<sentence>, code:<word>}; the old generic text stays
     * for hosts that send nothing readable. Five different host sentences used to collapse
     * into "Space changed or still in use".
     */
    private fun spacesRejection(response: okhttp3.Response): PolarisApiRejection {
        val fallback = if (response.code == 409) "Space changed or still in use. Refresh and try again."
            else "Could not update Spaces. Check the connection and device access in Polaris."
        val json = runCatching {
            response.body?.let { PolarisArtworkDiskCache.readBounded(it.byteStream(), 64 * 1024) }
                ?.let { JSONObject(it.toString(Charsets.UTF_8)) }
        }.getOrNull()
        val message = json?.optString("error")?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 400 && it.none { c -> c.code < 32 } }
        val code = json?.optString("code")?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 64 && it.all { c -> c.isLetterOrDigit() || c == '_' } }
        return PolarisApiRejection(response.code, code ?: "space_request_rejected", message ?: fallback)
    }

    fun getClientSettings(): PolarisClientSettings? {
        return try {
            val request = Request.Builder().url("$baseUrl/client-settings").build()
            executeGetWithRetry(request).use { response ->
                if (response.code != 200) return null
                parseClientSettingsResponse(JSONObject(response.body?.string() ?: return null))
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Client settings query failed: ${errorMessage(e)}")
            null
        }
    }

    fun updateClientSettings(
        streamDisplayMode: String? = null,
        displayMode: String? = null,
        clearDisplayMode: Boolean = false,
        virtualDisplayMode: String? = null,
        clearVirtualDisplayMode: Boolean = false,
        virtualDisplayScale: Double? = null,
        clearVirtualDisplayScale: Boolean = false,
        targetBitrateKbps: Int? = null,
        clearTargetBitrate: Boolean = false,
        adaptiveBitrateEnabled: Boolean? = null,
        aiOptimizerEnabled: Boolean? = null,
        aiAutoQualityEnabled: Boolean? = null,
        disconnectResumeTimeoutSeconds: Int? = null,
        mutationAuthority: (() -> Boolean)? = null,
    ): PolarisClientSettings? {
        retireDoctorAiRequests()
        return try {
            val body = buildClientSettingsUpdateBody(
                streamDisplayMode = streamDisplayMode,
                displayMode = displayMode,
                clearDisplayMode = clearDisplayMode,
                virtualDisplayMode = virtualDisplayMode,
                clearVirtualDisplayMode = clearVirtualDisplayMode,
                virtualDisplayScale = virtualDisplayScale,
                clearVirtualDisplayScale = clearVirtualDisplayScale,
                targetBitrateKbps = targetBitrateKbps,
                clearTargetBitrate = clearTargetBitrate,
                adaptiveBitrateEnabled = adaptiveBitrateEnabled,
                aiOptimizerEnabled = aiOptimizerEnabled,
                aiAutoQualityEnabled = aiAutoQualityEnabled,
                disconnectResumeTimeoutSeconds = disconnectResumeTimeoutSeconds
            )
            val canAffectActiveStream = streamDisplayMode != null ||
                targetBitrateKbps != null || adaptiveBitrateEnabled != null ||
                disconnectResumeTimeoutSeconds != null
            if (canAffectActiveStream) {
                val status = getSessionStatus() ?: return null
                if (status.isStreaming) {
                    if (!status.canAdjustHostTuning || status.appSessionId.isBlank() ||
                        status.sessionGeneration <= 0L
                    ) {
                        return null
                    }
                    body.put("app_session_id", status.appSessionId)
                    body.put("session_generation", status.sessionGeneration)
                }
            }
            if (mutationAuthority?.invoke() == false) return null
            val request = Request.Builder()
                .url("$baseUrl/client-settings")
                .post(okhttp3.RequestBody.create(
                    "application/json".toMediaTypeOrNull(),
                    body.toString()
                ))
                .build()
            executeWithTransientRetry(request, mutationAuthority).use { response ->
                val responseBody = response.body?.string().orEmpty()
                if (response.code != 200) {
                    LimeLog.warning("Nova: Client settings update rejected code=${response.code}")
                    parseTypedRejection(response.code, responseBody, mutationEnvelope = true)?.let {
                        throw PolarisApiRejectedException(it)
                    }
                    return null
                }
                val responseJson = JSONObject(responseBody.ifBlank { return null })
                if (!hasTypedLaunchModeAuthority(responseJson)) {
                    LimeLog.warning("Nova: Client settings update omitted typed launch-mode authority")
                    return null
                }
                parseClientSettingsResponse(responseJson)
            }
        } catch (e: PolarisApiRejectedException) {
            throw e
        } catch (e: Exception) {
            LimeLog.warning("Nova: Client settings update failed: ${errorMessage(e)}")
            null
        }
    }

    private fun getGamesPageOrThrow(
        search: String = "",
        source: String = "",
        limit: Int = 50,
        offset: Int = 0,
        environment: String = "",
    ): List<PolarisGame> {
        var url = "$baseUrl/games?limit=${limit.coerceAtLeast(1)}&offset=${offset.coerceAtLeast(0)}"
        if (environment == "desktop") url += "&environment=desktop"
        if (search.isNotEmpty()) url += "&search=$search"
        if (source.isNotEmpty()) url += "&source=$source"

        val request = Request.Builder().url(url).build()
        return executeGetWithRetry(request).use { response ->
            if (response.code != 200) {
                throw IOException("game library HTTP ${response.code}")
            }
            val body = response.body?.string() ?: throw IOException("empty game library response")
            try {
                val gamesArray = org.json.JSONObject(body).optJSONArray("games")
                    ?: throw IOException("invalid game library response")
                (0 until gamesArray.length()).map { index ->
                    val entry = gamesArray.getJSONObject(index)
                    try {
                        PolarisGameJsonAdapter.fromJson(entry)
                    } catch (e: Exception) {
                        // Which entry, and why. "invalid game library response"
                        // on its own leaves a player with a library that will
                        // not load and nothing to report but that it did not.
                        throw IOException("invalid game library entry " +
                            entry.optString("id", "#$index") + ": " + (e.message ?: e.javaClass.simpleName))
                    }
                }
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException("invalid game library response: " + (e.message ?: e.javaClass.simpleName))
            }
        }
    }

    /**
     * Fetch one best-effort game-library page for legacy callers.
     */
    fun getGames(search: String = "", source: String = "", limit: Int = 50, offset: Int = 0): List<PolarisGame> {
        return try {
            getGamesPageOrThrow(search = search, source = source, limit = limit, offset = offset)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            LimeLog.warning("Nova: Game library page fetch failed")
            emptyList()
        }
    }

    /**
     * Fetch every local page. Any failed page aborts instead of returning a successful prefix.
     */
    fun getAllGames(pageSize: Int = 100): List<PolarisGame> =
        paginateAllGames(pageSize) { offset ->
            getGamesPageOrThrow(limit = pageSize, offset = offset)
        }

    /**
     * Get the legacy cover art URL for a game. Unsafe IDs fail closed.
     */
    fun getCoverUrl(gameId: String): String =
        if (isSafeArtworkGameId(gameId)) {
            resolveManifestPath(serverAddress, resolvedHttpsPort, "/polaris/v1/games/$gameId/cover").orEmpty()
        } else ""

    fun getPreferredCoverUrl(game: PolarisGame): String =
        selectArtworkUrl(serverAddress, resolvedHttpsPort, game, PolarisGame.ARTWORK_KIND_POSTER).orEmpty()

    fun clearCoverCache() {
        synchronized(coverCache) {
            coverCache.evictAll()
        }
    }

    private fun parseBoundedArtworkJson(body: okhttp3.ResponseBody): JSONObject? {
        if (body.contentLength() > MAX_ARTWORK_JSON_BYTES) return null
        val bytes = PolarisArtworkDiskCache.readBounded(body.byteStream(), MAX_ARTWORK_JSON_BYTES) ?: return null
        return parseArtworkJsonBytes(bytes)
    }

    fun resolveArtwork(gameId: String, force: Boolean = false): PolarisGame.ArtworkManifest? {
        if (!isSafeArtworkGameId(gameId)) return null
        if (force) artworkResolveOnce.invalidate(gameId)
        return artworkResolveOnce.resolve(gameId) {
            try {
                val request = Request.Builder()
                    .url("$baseUrl/games/$gameId/artwork/resolve")
                    .post(okhttp3.RequestBody.create("application/json".toMediaTypeOrNull(), "{}"))
                    .build()
                executeArtwork(request).use { response ->
                    if (!response.isSuccessful) return@resolve null
                    response.body.let(::parseBoundedArtworkJson)?.let(::parseArtworkResolveResponse)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LimeLog.warning("Nova: artwork resolve failed for $gameId: ${errorMessage(e)}")
                null
            }
        }
    }


    fun updateArtworkForLibrary(gameId: String): PolarisArtworkUpdateResult {
        val path = artworkLibraryUpdatePath(gameId)
        val body = buildArtworkLibraryUpdateBody()
        try {
            val request = Request.Builder()
                .url("$baseUrl$path")
                .post(okhttp3.RequestBody.create("application/json".toMediaTypeOrNull(), body.toString()))
                .build()
            return executeArtwork(request).use { response ->
                if (!response.isSuccessful) {
                    if (response.code == 404 || response.code == 405 || response.code == 501) {
                        throw PolarisArtworkLibraryUpdateUnavailableException()
                    }
                    throw IOException("artwork library update HTTP ${response.code}")
                }
                val json = parseBoundedArtworkJson(response.body)
                    ?: throw IOException("invalid artwork library update response")
                val result = parseArtworkLibraryUpdateResponse(json)
                    ?: throw PolarisArtworkLibraryUpdateUnavailableException()
                artworkResolveOnce.invalidate(gameId)
                clearCoverCache()
                result
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LimeLog.warning("Nova: artwork library update failed for $gameId: ${errorMessage(e)}")
            throw e
        }
    }

    fun searchArtworkCandidates(gameId: String, query: String): List<PolarisArtworkMatchCandidate> {
        if (!isSafeArtworkGameId(gameId)) return emptyList()
        val sanitizedQuery = sanitizedCandidateTitle(query) ?: return emptyList()
        return try {
            val url = "$baseUrl/games/$gameId/artwork/candidates".toHttpUrl().newBuilder()
                .addQueryParameter("query", sanitizedQuery)
                .build()
            executeArtwork(Request.Builder().url(url).build()).use { response ->
                if (!response.isSuccessful) {
                    val failure = runCatching { parseBoundedArtworkJson(response.body) }.getOrNull()
                    throw PolarisArtworkSearchUnavailableException(
                        com.papi.nova.ui.NovaArtworkSearchFailure.codeFrom(failure),
                        response.code,
                    )
                }
                val json = parseBoundedArtworkJson(response.body)
                    ?: throw IOException("artwork candidate search returned an invalid response")
                parseArtworkCandidates(json, gameId, serverAddress, resolvedHttpsPort)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LimeLog.warning("Nova: artwork candidate search failed for $gameId: ${errorMessage(e)}")
            throw e
        }
    }

    fun listArtworkChoices(
        gameId: String,
        candidate: PolarisArtworkMatchCandidate,
        kind: String,
    ): List<PolarisArtworkChoice> {
        require(isSafeArtworkGameId(gameId))
        val normalizedKind = kind.trim().lowercase()
        require(normalizedKind in ARTWORK_KINDS)
        val body = buildArtworkChoiceBody(candidate)
        try {
            val request = Request.Builder()
                .url("$baseUrl/games/$gameId/artwork/choices/$normalizedKind")
                .post(okhttp3.RequestBody.create("application/json".toMediaTypeOrNull(), body.toString()))
                .build()
            return executeArtwork(request).use { response ->
                if (!response.isSuccessful) {
                    throw IOException("artwork choices HTTP ${response.code}")
                }
                val json = parseBoundedArtworkJson(response.body)
                    ?: throw IOException("invalid artwork choices response")
                parseArtworkChoices(json, gameId, normalizedKind, serverAddress, resolvedHttpsPort)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LimeLog.warning("Nova: artwork choices failed for $gameId/$normalizedKind: ${errorMessage(e)}")
            throw e
        }
    }


    fun applyArtworkMatch(
        gameId: String,
        candidate: PolarisArtworkMatchCandidate,
        kinds: List<String> = ARTWORK_KINDS,
    ): PolarisGame.ArtworkManifest? {
        if (!isSafeArtworkGameId(gameId)) return null
        val body = runCatching { buildArtworkMatchBody(candidate, kinds) }.getOrNull() ?: return null
        val request = Request.Builder()
            .url("$baseUrl/games/$gameId/artwork/match")
            .post(okhttp3.RequestBody.create("application/json".toMediaTypeOrNull(), body.toString()))
            .build()
        return executeArtworkManifestMutation(gameId, request, "apply")
    }

    fun applyArtworkSelections(
        gameId: String,
        candidate: PolarisArtworkMatchCandidate,
        selections: Map<String, PolarisArtworkChoice>,
    ): PolarisGame.ArtworkManifest? {
        require(isSafeArtworkGameId(gameId))
        val body = buildArtworkSelectionBody(candidate, selections)
        val request = Request.Builder()
            .url("$baseUrl/games/$gameId/artwork/match")
            .post(okhttp3.RequestBody.create("application/json".toMediaTypeOrNull(), body.toString()))
            .build()
        return executeArtworkManifestMutation(gameId, request, "selected apply")
    }


    fun clearArtworkOverride(gameId: String): PolarisGame.ArtworkManifest? {
        if (!isSafeArtworkGameId(gameId)) return null
        val request = Request.Builder()
            .url("$baseUrl/games/$gameId/artwork/override")
            .delete()
            .build()
        return executeArtworkManifestMutation(gameId, request, "clear")
    }

    private fun executeArtworkManifestMutation(gameId: String, request: Request, operation: String): PolarisGame.ArtworkManifest? {
        return try {
            executeArtwork(request).use { response ->
                if (!response.isSuccessful) return null
                val json = parseBoundedArtworkJson(response.body)
                val manifest = json?.let(::parseArtworkResolveResponse)
                if (manifest != null) {
                    artworkResolveOnce.invalidate(gameId)
                    clearCoverCache()
                }
                manifest
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LimeLog.warning("Nova: artwork $operation failed for $gameId: ${errorMessage(e)}")
            null
        }
    }

    fun loadArtworkCandidatePreviewInto(view: ImageView, candidate: PolarisArtworkMatchCandidate) {
        val url = candidate.posterPreviewUrl ?: return
        loadTrustedArtworkPreviewInto(view, url)
    }

    fun loadArtworkChoicePreviewInto(view: ImageView, choice: PolarisArtworkChoice) {
        if (choice.kind !in ARTWORK_KINDS) return
        loadTrustedArtworkPreviewInto(view, choice.previewUrl)
    }

    private fun loadTrustedArtworkPreviewInto(view: ImageView, url: String) {
        if (!isTrustedCandidatePreviewUrl(url, serverAddress, resolvedHttpsPort)) return
        val requestMarker = Any()
        view.setTag(R.id.nova_artwork_request_key, requestMarker)
        view.setImageResource(R.drawable.nova_cover_placeholder)
        (view.getTag(R.id.nova_artwork_job) as? Job)?.cancel()
        val job = imageScope.launch {
            val fetched = fetchArtwork(url, PREVIEW_TARGET_WIDTH, PREVIEW_TARGET_HEIGHT) ?: return@launch
            withContext(Dispatchers.Main) {
                if (view.getTag(R.id.nova_artwork_request_key) === requestMarker) view.setImageBitmap(fetched.bitmap)
            }
        }
        view.setTag(R.id.nova_artwork_job, job)
        job.invokeOnCompletion {
            view.post { if (view.getTag(R.id.nova_artwork_job) === job) view.setTag(R.id.nova_artwork_job, null) }
        }
    }


    fun loadCoverInto(view: ImageView, game: PolarisGame) {
        loadArtworkInto(view, game, PolarisGame.ARTWORK_KIND_POSTER)
    }

    private data class ArtworkLoadSpec(
        val gameId: String,
        val gameName: String,
        val ordinaryGame: Boolean,
        val kind: String,
        val imageUrl: String?,
        val revision: String,
        val legacyPoster: Boolean,
        val targetWidth: Int,
        val targetHeight: Int,
        val cacheKey: String,
        val cacheOnDisk: Boolean,
    )

    private fun buildArtworkLoadSpec(game: PolarisGame, kind: String): ArtworkLoadSpec {
        val normalizedKind = kind.trim().lowercase()
        val manifestAsset = game.artworkAsset(normalizedKind)?.takeIf { it.cached }
        val manifestUrl = manifestAsset?.let {
            resolveManifestPath(serverAddress, resolvedHttpsPort, it.url)
        }
        val usesManifest = manifestUrl != null
        val imageUrl = manifestUrl
            ?: selectArtworkUrl(serverAddress, resolvedHttpsPort, game, normalizedKind)
        // Space artwork comes through its own route without a manifest asset, but the
        // manifest revision still says when it changed, which is all the disk cache needs.
        val spaceArtwork = !usesManifest && game.space != null && imageUrl?.contains("/space-artwork/") == true
        val legacyPoster = !usesManifest && game.space == null && normalizedKind == PolarisGame.ARTWORK_KIND_POSTER
        val revision = if (usesManifest || spaceArtwork || legacyPoster) game.artwork?.revision.orEmpty() else ""
        val cacheOnDisk = usesManifest || (spaceArtwork && revision.isNotBlank())
        // The decode bucket is part of the cache key: a poster-res bitmap must never be
        // served where the full-screen hero bucket is expected, and vice versa.
        val (targetWidth, targetHeight) = artworkTargetSize(normalizedKind)
        val sizeBucket = "w${targetWidth}h$targetHeight"
        val cacheKey = if (usesManifest) {
            "polaris-artwork:${game.id}:$normalizedKind:$revision:$sizeBucket:$manifestUrl"
        } else if (legacyPoster) {
            "polaris-cover:${artworkPresentationKey(game, normalizedKind)}:$sizeBucket"
        } else {
            "polaris-cover:${game.id}:$normalizedKind:$revision:$sizeBucket:${game.coverUrl}"
        }

        return ArtworkLoadSpec(
            gameId = game.id,
            gameName = game.name,
            ordinaryGame = usesGameTitleCard(game),
            kind = normalizedKind,
            imageUrl = imageUrl,
            revision = revision,
            legacyPoster = legacyPoster,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            cacheKey = cacheKey,
            cacheOnDisk = cacheOnDisk,
        )
    }

    private fun cachedCover(cacheKey: String): Bitmap? = synchronized(coverCache) {
        coverCache.get(cacheKey)
    }

    private fun cacheCover(cacheKey: String, bitmap: Bitmap) = synchronized(coverCache) {
        coverCache.put(cacheKey, bitmap)
    }

    private suspend fun resolveArtworkBitmap(spec: ArtworkLoadSpec): Bitmap? {
        val imageUrl = spec.imageUrl ?: return null
        cachedCover(spec.cacheKey)?.let { return it }

        val exactDisk = if (spec.cacheOnDisk) {
            artworkDiskCache.load(
                spec.gameId,
                spec.kind,
                spec.revision,
                allowStale = false,
                spec.targetWidth,
                spec.targetHeight,
            )
        } else null
        val bitmap = exactDisk ?: run {
            val fetched = fetchArtwork(imageUrl, spec.targetWidth, spec.targetHeight)
            if (fetched != null && !(spec.legacyPoster && isStockLegacyBox(fetched.bytes))) {
                if (spec.cacheOnDisk) {
                    artworkDiskCache.store(
                        spec.gameId,
                        spec.kind,
                        spec.revision,
                        fetched.bytes,
                        fetched.mimeType,
                    )
                }
                fetched.bitmap
            } else if (spec.cacheOnDisk) {
                artworkDiskCache.load(
                    spec.gameId,
                    spec.kind,
                    spec.revision,
                    allowStale = true,
                    spec.targetWidth,
                    spec.targetHeight,
                )
            } else null
        }
        if (bitmap != null) cacheCover(spec.cacheKey, bitmap)
        return bitmap
    }

    internal suspend fun loadShortcutIcon(game: PolarisGame): Bitmap? =
        resolveArtworkBitmap(buildArtworkLoadSpec(game, PolarisGame.ARTWORK_KIND_ICON))

    /** The poster a launcher shows as the game's cover, through the same caches as the library. */
    internal suspend fun loadExportPoster(game: PolarisGame): Bitmap? =
        resolveArtworkBitmap(buildArtworkLoadSpec(game, PolarisGame.ARTWORK_KIND_POSTER))

    private fun setArtworkPlaceholder(view: ImageView, spec: ArtworkLoadSpec) {
        // A poster still names its game while artwork is loading or unavailable. Real
        // artwork, including the existing stale-disk fallback, replaces this image.
        if (spec.kind == PolarisGame.ARTWORK_KIND_POSTER) {
            view.setImageDrawable(if (spec.ordinaryGame) com.papi.nova.ui.PolarisGamePoster(view.context, spec.gameName)
                else com.papi.nova.ui.NovaUtilityTitleCard(view.context, spec.gameName))
        } else {
            view.setImageResource(R.drawable.nova_cover_placeholder)
        }
    }

    fun loadArtworkInto(view: ImageView, game: PolarisGame, kind: String) {
        val space = game.space
        if (kind.trim().lowercase() == PolarisGame.ARTWORK_KIND_POSTER && space?.target == "big-picture-v1" &&
            com.papi.nova.manager.WorkerLaunchContract.libraryIdentity(game.id) == (space.id to space.target)) {
            view.setTag(R.id.nova_artwork_request_key, "bundled-steam:${game.id}")
            (view.getTag(R.id.nova_artwork_job) as? Job)?.cancel()
            view.setTag(R.id.nova_artwork_job, null)
            view.setImageResource(R.drawable.nova_steam_big_picture)
            return
        }
        // A title the host has no artwork for gets a poster of its own: the placeholder with its
        // name on it. Without one, every such title was the same blank tile.
        if (kind.trim().lowercase() == PolarisGame.ARTWORK_KIND_POSTER && hostHasNoArtworkFor(game)) {
            view.setTag(R.id.nova_artwork_request_key, "title-card:${game.id}:${game.name}")
            (view.getTag(R.id.nova_artwork_job) as? Job)?.cancel()
            view.setTag(R.id.nova_artwork_job, null)
            view.setImageDrawable(com.papi.nova.ui.NovaUtilityTitleCard(view.context, game.name))
            return
        }
        val spec = buildArtworkLoadSpec(game, kind)

        view.setTag(R.id.nova_artwork_request_key, spec.cacheKey)
        setArtworkPlaceholder(view, spec)
        (view.getTag(R.id.nova_artwork_job) as? Job)?.cancel()
        if (spec.imageUrl == null) return

        cachedCover(spec.cacheKey)?.let { cached ->
            view.setImageBitmap(cached)
            return
        }

        val job = imageScope.launch {
            val bitmap = resolveArtworkBitmap(spec)
            withContext(Dispatchers.Main) {
                if (view.getTag(R.id.nova_artwork_request_key) != spec.cacheKey) return@withContext
                if (bitmap != null) {
                    view.setImageBitmap(bitmap)
                } else {
                    setArtworkPlaceholder(view, spec)
                    LimeLog.warning("Nova: ${spec.kind} artwork load failed for ${spec.gameName}")
                }
            }
        }
        view.setTag(R.id.nova_artwork_job, job)
        job.invokeOnCompletion {
            view.post { if (view.getTag(R.id.nova_artwork_job) === job) view.setTag(R.id.nova_artwork_job, null) }
        }
    }

    private data class FetchedArtwork(val bytes: ByteArray, val mimeType: String, val bitmap: Bitmap)

    private suspend fun fetchArtwork(url: String, targetWidth: Int = 0, targetHeight: Int = 0): FetchedArtwork? {
        val requestClass = artworkRequestLogLabel(url)
        repeat(3) { attempt ->
            try {
                val request = Request.Builder().url(url).build()
                awaitArtworkResponse(artworkClient.newCall(request)).use { response ->
                    if (!response.isSuccessful) {
                        LimeLog.warning("Nova: artwork request failed [$requestClass] code=${response.code}")
                        return null
                    }
                    val body = response.body ?: return null
                    val mimeType = response.header("Content-Type") ?: body.contentType()?.toString()
                    if (!PolarisArtworkDiskCache.isSupportedImageMime(mimeType)) {
                        LimeLog.warning("Nova: artwork MIME rejected [$requestClass] type=${mimeType ?: "missing"}")
                        return null
                    }
                    val contentLength = body.contentLength()
                    if (contentLength > PolarisArtworkDiskCache.MAX_IMAGE_BYTES) return null
                    val bytes = body.byteStream().use {
                        PolarisArtworkDiskCache.readBounded(it, PolarisArtworkDiskCache.MAX_IMAGE_BYTES)
                    } ?: return null
                    if (!PolarisArtworkDiskCache.hasSupportedImageSignature(bytes, mimeType)) return null
                    val bitmap = PolarisArtworkDiskCache.decodeBounded(bytes, targetWidth, targetHeight)
                    if (bitmap != null) return FetchedArtwork(bytes, mimeType.orEmpty(), bitmap)
                    LimeLog.warning("Nova: artwork decode failed [$requestClass] bytes=${bytes.size}")
                    return null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (attempt == 2) {
                    LimeLog.warning("Nova: artwork fetch failed [$requestClass]: ${e.javaClass.simpleName}")
                }
                if (attempt < 2) delay((attempt + 1) * 150L)
            }
        }
        return null
    }

    // Decode buckets are fixed per artwork kind rather than measured from the view:
    // AndroidView cells call this before layout, and stable buckets keep cache keys stable.
    private fun artworkTargetSize(kind: String): Pair<Int, Int> = when (kind) {
        PolarisGame.ARTWORK_KIND_HERO -> 1920 to 1080
        PolarisGame.ARTWORK_KIND_LOGO -> 640 to 360
        PolarisGame.ARTWORK_KIND_ICON -> 256 to 256
        else -> PREVIEW_TARGET_WIDTH to PREVIEW_TARGET_HEIGHT
    }

    /**
     * Toggle MangoHud for a game via Polaris API.
     */
    fun setMangoHud(gameId: String, enabled: Boolean): Boolean {
        retireDoctorAiRequests()
        return try {
            val body = buildMangoHudUpdateBody(gameId, enabled)
            val request = Request.Builder()
                .url("$baseUrl/games/$gameId/mangohud")
                .post(okhttp3.RequestBody.create(
                    "application/json".toMediaTypeOrNull(),
                    body.toString()
                ))
                .build()
            executeWithTransientRetry(request).use { response ->
                response.code == 200
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: MangoHud toggle failed: ${errorMessage(e)}")
            false
        }
    }

    fun setSteamLaunchMode(gameId: String, mode: String): String? {
        retireDoctorAiRequests()
        return try {
            val normalizedMode = PolarisGame.SteamLaunchContract.normalizeMode(mode)
            val body = buildSteamLaunchModeUpdateBody(gameId, normalizedMode)
            val request = Request.Builder()
                .url("$baseUrl/games/$gameId/steam-launch-mode")
                .post(okhttp3.RequestBody.create(
                    "application/json".toMediaTypeOrNull(),
                    body.toString()
                ))
                .build()
            executeWithTransientRetry(request).use { response ->
                val responseBody = response.body?.string().orEmpty()
                if (response.code != 200) {
                    LimeLog.warning("Nova: Steam launch mode update rejected code=${response.code}")
                    return null
                }
                val json = JSONObject(responseBody.ifBlank { "{}" })
                PolarisGame.SteamLaunchContract.normalizeMode(json.optString("mode", normalizedMode))
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Steam launch mode update failed: ${errorMessage(e)}")
            null
        }
    }

    /**
     * Execute an evidence-gated Doctor action on Polaris.
     */
    fun runDoctorAction(
        actionId: String,
        appSessionId: String,
        sessionGeneration: Long = 0L,
        appUuid: String = "",
        sourceResultId: String = "",
        targetBitrateKbps: Int = 0,
        controllerRevision: Long = 0L,
        evidenceRevision: Long = 0L,
        runId: String = "",
        requestId: String = "",
        confirmed: Boolean = false,
        goalSource: String = ""
    ): PolarisDoctorActionResult? {
        retireDoctorAiRequests()
        if (actionId in setOf("lower_bitrate", "restore_quality") && requestId.isBlank()) {
            return PolarisDoctorActionResult(
                status = false,
                error = "Doctor Auto Fix requires an idempotency request ID"
            )
        }
        return try {
            val body = buildDoctorActionBody(
                actionId = actionId,
                appSessionId = appSessionId,
                sessionGeneration = sessionGeneration,
                appUuid = appUuid,
                sourceResultId = sourceResultId,
                targetBitrateKbps = targetBitrateKbps,
                controllerRevision = controllerRevision,
                evidenceRevision = evidenceRevision,
                runId = runId,
                requestId = requestId,
                confirmed = confirmed,
                goalSource = goalSource
            )
            val request = Request.Builder()
                .url("$baseUrl/doctor/action")
                .post(okhttp3.RequestBody.create(
                    "application/json".toMediaTypeOrNull(),
                    body.toString()
                ))
                .build()
            val response = if (actionId in setOf("lower_bitrate", "restore_quality")) {
                executeIdempotentDoctorAction(request)
            } else {
                // Verification and Undo are state transitions and remain single-shot.
                executeNonRetryable(request)
            }
            response.use {
                parseDoctorActionHttpResponse(
                    statusCode = it.code,
                    responseBody = it.body?.string().orEmpty(),
                    actionId = actionId,
                    requestedRunId = runId,
                    requestedRequestId = requestId,
                    requestedAppSessionId = appSessionId,
                    requestedSessionGeneration = sessionGeneration
                )
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Doctor action failed: ${errorMessage(e)}")
            null
        }
    }

    fun getPyrowaveAdvice(width: Int, height: Int, fps: Int, chroma444: Boolean,
        capabilities: PolarisCapabilities): PolarisPyrowaveAdvice? {
        if (!capabilities.features.pyrowaveAdviceV1 || width !in 1..16384 ||
            height !in 1..16384 || fps !in 1..1000) return null
        return try {
            val chroma = if (chroma444) "444" else "420"
            val request = Request.Builder().url("$baseUrl/pyrowave/advice?width=$width&height=$height&fps=$fps&chroma=$chroma").build()
            executeWithTransientRetry(request).use { response ->
                if (response.code == 200) PolarisPyrowaveAdvice.parse(JSONObject(response.body?.string().orEmpty())) else null
            }
        } catch (_: Exception) { null }
    }

    /**
     * Set the stream bitrate mid-session without reconnecting.
     */
    fun setBitrate(bitrateKbps: Int): Boolean = setBitrate(bitrateKbps, null)

    /** This route consumes encoder kbps. The stream-tier controller converts request units. */
    fun setBitrate(bitrateKbps: Int, observed: PolarisSessionStatus?, acknowledged: ((Int) -> Unit)? = null): Boolean {
        val result = setBitrateResult(bitrateKbps, observed)
        if (result is PolarisBitrateWriteResult.Applied) {
            acknowledged?.invoke(result.encoderKbps)
            return true
        }
        return false
    }

    fun setBitrateResult(encoderKbps: Int, observed: PolarisSessionStatus?, currentTarget: (() -> Boolean)? = null): PolarisBitrateWriteResult {
        retireDoctorAiRequests()
        if (encoderKbps !in 1000..com.papi.nova.preferences.NovaBitrateAdvice.MANUAL_MAX_KBPS) return PolarisBitrateWriteResult.Failed
        if (currentTarget?.invoke() == false) return PolarisBitrateWriteResult.SessionChanged
        return try {
            val status = getSessionStatus() ?: return PolarisBitrateWriteResult.Failed
            if (currentTarget?.invoke() == false) return PolarisBitrateWriteResult.SessionChanged
            if (!status.streamingActive || status.shutdownRequested || status.isViewer ||
                (observed != null && (status.appSessionId != observed.appSessionId ||
                    status.sessionGeneration != observed.sessionGeneration))) return PolarisBitrateWriteResult.SessionChanged
            if (!status.canAdjustHostTuning || status.appSessionId.isBlank() || status.sessionGeneration <= 0L)
                return PolarisBitrateWriteResult.Failed
            val body = JSONObject().put("bitrate_kbps",encoderKbps).put("app_session_id",status.appSessionId)
                .put("session_generation",status.sessionGeneration)
            val request = Request.Builder().url("$baseUrl/session/bitrate")
                .post(okhttp3.RequestBody.create("application/json".toMediaTypeOrNull(),body.toString())).build()
            if (currentTarget?.invoke() == false) return PolarisBitrateWriteResult.SessionChanged
            executeNonRetryable(request).use { response ->
                if (response.code == 409) return PolarisBitrateWriteResult.SessionChanged
                if (response.code != 200) return PolarisBitrateWriteResult.Failed
                val receipt=JSONObject(response.body?.string().orEmpty())
                val actual=receipt.opt("bitrate_kbps") as? Number ?: return PolarisBitrateWriteResult.Failed
                if (receipt.opt("status") != true || actual.toDouble()%1.0 != 0.0 || actual.toDouble() !in 1000.0..com.papi.nova.preferences.NovaBitrateAdvice.MANUAL_MAX_KBPS.toDouble())
                    return PolarisBitrateWriteResult.Failed
                PolarisBitrateWriteResult.Applied(actual.toInt(),status)
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Bitrate change failed: ${errorMessage(e)}")
            PolarisBitrateWriteResult.Failed
        }
    }

    /**
     * Compatibility name for Live Tuning; AI explanation readiness is independent.
     */
    fun setAdaptiveBitrateEnabled(enabled: Boolean): Boolean =
        setLiveTuningEnabled(enabled, mutableSessionStatus.value ?: getSessionStatus())

    fun setLiveTuningEnabled(enabled: Boolean, observed: PolarisSessionStatus?): Boolean = synchronized(statusObservationLock) {
        retireDoctorAiRequests()
        val status = observed?.takeIf {
            it.canAdjustHostTuning && it.appSessionId.isNotBlank() && it.sessionGeneration > 0L
        } ?: return false
        if (status.liveTuningPresent && status.liveTuning == null) return false
        return try {
            val body = JSONObject().apply {
                put("enabled", enabled)
                put("app_session_id", status.appSessionId)
                put("session_generation", status.sessionGeneration)
                status.liveTuning?.let { put("configuration_revision", it.configurationRevision) }
            }
            val request = Request.Builder().url("$baseUrl/session/adaptive-bitrate")
                .post(okhttp3.RequestBody.create("application/json".toMediaTypeOrNull(), body.toString())).build()
            // A lost response must refresh; never replay a stale operator decision.
            executeNonRetryable(request).use { response ->
                val result = JSONObject(response.body?.string().orEmpty())
                val live = LiveTuningStatus.parse(result.optJSONObject("live_tuning"))
                if (live != null && live.sessionGeneration == status.sessionGeneration && live.appSessionId == status.appSessionId) {
                    acceptLiveTuningEvent(live)
                }
                response.code == 200 && result.optBoolean("status")
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Live Tuning save failed: ${errorMessage(e)}")
            publishStatus(null)
            false
        }
    }

    /**
     * Legacy compatibility name for the host Live Tuning preference.
     */
    fun setAiAutoQualityEnabled(enabled: Boolean): Boolean {
        return setAdaptiveBitrateEnabled(enabled)
    }

    /**
     * Toggle the AI optimizer state for subsequent launches.
     */
    fun setAiOptimizerEnabled(enabled: Boolean): Boolean {
        retireDoctorAiRequests()
        return try {
            val body = org.json.JSONObject().apply { put("enabled", enabled) }
            val request = Request.Builder()
                .url("$baseUrl/session/ai-optimizer")
                .post(okhttp3.RequestBody.create(
                    "application/json".toMediaTypeOrNull(),
                    body.toString()
                ))
                .build()
            executeWithTransientRetry(request).use { response ->
                response.code == 200
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: AI optimizer toggle failed: ${errorMessage(e)}")
            false
        }
    }

    /**
     * Toggle the host cursor visibility during an active Polaris session.
     */
    fun setCursorVisibility(visible: Boolean): Boolean {
        retireDoctorAiRequests()
        return try {
            val body = org.json.JSONObject().apply { put("visible", visible) }
            val request = Request.Builder()
                .url("$baseUrl/session/cursor")
                .post(okhttp3.RequestBody.create(
                    "application/json".toMediaTypeOrNull(),
                    body.toString()
                ))
                .build()
            executeWithTransientRetry(request).use { response ->
                response.code == 200
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Cursor visibility change failed: ${errorMessage(e)}")
            false
        }
    }

    /**
     * Report the client-side presentation state that Nova actually applied.
     */
    fun reportClientPresentation(status: String,
                                 appliedRefreshRateHz: Double,
                                 displayModeId: Int,
                                 displayMode: String,
                                 decoder: String,
                                 reason: String,
                                 targetRefreshRateHz: Double,
                                 refreshRatePolicy: String): Boolean {
        return try {
            val presentation = org.json.JSONObject().apply {
                put("status", status)
                if (appliedRefreshRateHz > 0.0) put("applied_refresh_rate_hz", appliedRefreshRateHz)
                if (displayModeId > 0) put("display_mode_id", displayModeId)
                if (displayMode.isNotBlank()) put("display_mode", displayMode)
                if (decoder.isNotBlank()) put("decoder", decoder)
                if (reason.isNotBlank()) put("reason", reason)
                if (targetRefreshRateHz > 0.0) put("target_refresh_rate_hz", targetRefreshRateHz)
                if (refreshRatePolicy.isNotBlank()) put("refresh_rate_policy", refreshRatePolicy)
            }
            reportClientSettings(clientPresentation = presentation) != null
        } catch (e: Exception) {
            LimeLog.warning("Nova: Client presentation report failed: ${errorMessage(e)}")
            false
        }
    }

    /**
     * Report the client runtime and the stream settings Nova actually applied.
     * Polaris treats this as the client side of the Auto Safe sync contract.
     */
    fun reportClientSettings(syncMode: String = "auto_safe",
                             manualOverride: Boolean = false,
                             deviceCapabilities: JSONObject? = null,
                             clientRuntime: JSONObject? = null,
                             appliedStreamSettings: JSONObject? = null,
                             clientPresentation: JSONObject? = null,
                             displaySession: DisplayPreviewSession? = null): PolarisSessionStatus.SyncStatus? {
        if (manualOverride) retireDoctorAiRequests()
        // A queued snapshot that lost its session must not overwrite the new stream's
        // reading, even as an unscoped "last used" report. The host also checks the pair.
        if (displaySession != null && !displaySession.matches(sessionStatusUpdates.value)) return null
        return try {
            val body = buildClientSettingsBody(
                syncMode = syncMode,
                manualOverride = manualOverride,
                deviceCapabilities = deviceCapabilities,
                clientRuntime = clientRuntime,
                appliedStreamSettings = appliedStreamSettings,
                clientPresentation = clientPresentation,
                displaySession = displaySession
            )
            val request = Request.Builder()
                .url("$baseUrl/client-settings")
                .post(okhttp3.RequestBody.create(
                    "application/json".toMediaTypeOrNull(),
                    body.toString()
                ))
                .build()
            execute(request).use { response ->
                if (response.code != 200) return null
                val responseJson = JSONObject(response.body?.string() ?: return null)
                val statusJson = JSONObject().apply {
                    responseJson.optJSONObject("sync_status")?.let { put("sync_status", it) }
                    responseJson.optJSONObject("client_settings")?.let { put("client_settings", it) }
                    responseJson.optJSONObject("stream_policy")?.let { put("stream_policy", it) }
                    responseJson.optJSONObject("health")?.let { put("health", it) }
                }
                parseSessionStatusResponse(statusJson).syncStatus
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Client settings sync failed: ${errorMessage(e)}")
            null
        }
    }

    /** One explicit paired explanation request. No retry, provider choice or action fallback. */
    internal suspend fun explainDoctorReading(request: DoctorAiRequest, stillCurrent: () -> Boolean): DoctorAiResponse {
        fun current(): Boolean {
            val reading = doctorAiReadings.current
            return stillCurrent() && reading.supported && reading.fresh(System.nanoTime() / 1_000_000) &&
                reading.descriptor?.enabled == true && reading.descriptor.permitted && reading.scope == request.scope
        }
        if (!current()) return DoctorAiResponse()
        return try {
            val call = DoctorAiHttp.client(clientForCall()).newCall(DoctorAiHttp.request(baseUrl, request))
            DoctorAiHttp.execute(call, request, ::current)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { DoctorAiResponse() }
    }

    /**
     * Send raw cumulative media counters for host-derived live Doctor evidence.
     * The exact host app/session identity is mandatory and the request is never
     * retried, so a delayed sample cannot cross a stream generation.
     */
    suspend fun sendLiveMediaTelemetry(
        sample: PerfOverlaySample,
        appSessionId: String,
        sessionGeneration: Long,
        targetFps: Double,
        refreshRateHz: Double,
        bitrateKbps: Int,
        topology: String,
        hdr: Boolean,
        frameSubmission: (() -> com.papi.nova.binding.video.FrameSubmissionReport?)? = null
    ): Boolean {
        if (appSessionId.isBlank() || sessionGeneration <= 0L ||
            sample.monotonicTimestampMs <= 0L || sample.framesExpected < 0L ||
            sample.framesReceived < 0L || sample.framesLost < 0L
        ) {
            return false
        }
        return try {
            val body = buildLiveMediaTelemetryBody(
                sample = sample,
                appSessionId = appSessionId,
                sessionGeneration = sessionGeneration,
                targetFps = targetFps,
                refreshRateHz = refreshRateHz,
                bitrateKbps = bitrateKbps,
                topology = topology,
                hdr = hdr,
                // Evaluate on the actual coroutine immediately before constructing the request.
                frameSubmission = if (latestCapabilities?.features?.liveMediaFrameSubmissionV1 == true)
                    frameSubmission?.invoke() else null,
                frameSubmissionSupported = latestCapabilities?.features?.liveMediaFrameSubmissionV1 == true
            )
            val request = Request.Builder()
                .url("$baseUrl/session/telemetry")
                .post(okhttp3.RequestBody.create(
                    "application/json".toMediaTypeOrNull(),
                    body.toString()
                ))
                .build()
            executeCancellableHttpCall(newNonRetryableCall(request)) { response ->
                val responseBody = response.body?.string()
                if (response.code != 200 || responseBody == null) {
                    false
                } else {
                    val json = JSONObject(responseBody)
                    json.opt("status") is Boolean && json.getBoolean("status")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /** Resolve deterministic launch settings for a device and game. */
    @JvmOverloads
    fun getOptimization(
        device: String,
        game: String,
        preference: String = "",
        mode: String = "",
        topologyLocked: Boolean = false,
        mirrorDesktop: Boolean = false,
        forcePrivateAfterSteamClose: Boolean = false,
        width: Int = 0,
        height: Int = 0,
        fps: Float = 0f,
        displayLocked: Boolean = false,
        bitrateKbps: Int = 0,
        bitrateLocked: Boolean = false,
        hdr: Boolean? = null,
        clientMaxFps: Float = 0f,
        launchBounded: Boolean = false,
        encoderBackend: String = "",
        manualBitrateMaximumKbps: Int? = null,
        codec: String = ""
    ): org.json.JSONObject? {
        return try {
            // This API object belongs to one paired host. Shortcut and game-page preflights
            // may arrive before any feature probe; never borrow another host's ceiling.
            // Game supplies the same frozen ceiling used by its launch envelope. Other
            // callers resolve their own paired host here.
            val observedMaximum = manualBitrateMaximumKbps ?: getLaunchCapabilities()?.features?.manualBitrateMaxKbps
            val url = "$baseUrl${buildOptimizationPath(
                device = device,
                game = game,
                preference = preference,
                mode = mode,
                topologyLocked = topologyLocked,
                mirrorDesktop = mirrorDesktop,
                forcePrivateAfterSteamClose = forcePrivateAfterSteamClose,
                width = width,
                height = height,
                fps = fps,
                displayLocked = displayLocked,
                bitrateKbps = bitrateKbps.coerceAtMost(com.papi.nova.preferences.NovaBitrateAdvice.manualMaximum(
                    observedMaximum)),
                bitrateLocked = bitrateLocked,
                hdr = hdr,
                clientMaxFps = clientMaxFps,
                encoderBackend = encoderBackend,
                codec = codec
            )}"
            val request = Request.Builder().url(url).get().build()
            LimeLog.info("Nova: Optimization query start for $url")
            val response = if (launchBounded) {
                executeLaunchPolicyGet(request)
            } else {
                executeGetWithRetry(request)
            }
            response.use {
                val body = it.body?.string().orEmpty()
                if (it.code == 200) {
                    LimeLog.info("Nova: Optimization query HTTP 200 for $url")
                    val responseBody = body.ifBlank { "{}" }
                    LimeLog.info("Nova: Optimization query body received (${responseBody.length} bytes)")
                    org.json.JSONObject(responseBody)
                } else {
                    LimeLog.warning("Nova: Optimization query returned HTTP ${it.code} for $url")
                    parseTypedRejection(it.code, body, mutationEnvelope = false)?.let { rejection ->
                        throw PolarisApiRejectedException(rejection)
                    }
                    null
                }
            }
        } catch (e: PolarisApiRejectedException) {
            throw e
        } catch (e: Exception) {
            LimeLog.warning("Nova: Optimization query failed: ${errorMessage(e)}")
            null
        }
    }

    /**
     * Clear the saved Auto Quality profile for a single device+game combo.
     */
    fun clearOptimizerProfile(device: String, game: String): Boolean? {
        retireDoctorAiRequests()
        return try {
            val body = buildOptimizerProfileClearBody(device, game)
            val request = Request.Builder()
                .url("$baseUrl/optimizer/profile/clear")
                .post(okhttp3.RequestBody.create(
                    "application/json".toMediaTypeOrNull(),
                    body.toString()
                ))
                .build()
            executeWithTransientRetry(request).use { response ->
                if (response.code != 200) return null
                val responseJson = JSONObject(response.body?.string() ?: "{}")
                responseJson.optBoolean("cleared", false)
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Optimizer profile clear failed: ${errorMessage(e)}")
            null
        }
    }

    /**
     * Fetch the merged optimizer profile audit list for this paired device.
     */
    fun getOptimizerProfiles(): org.json.JSONObject? {
        return try {
            val request = Request.Builder()
                .url("$baseUrl/optimizer/profiles")
                .get()
                .build()
            executeGetWithRetry(request).use { response ->
                if (response.code == 200) {
                    org.json.JSONObject(response.body?.string() ?: "{}")
                } else null
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Optimizer profiles query failed: ${errorMessage(e)}")
            null
        }
    }

    /**
     * Clear all saved Auto Quality profiles for this paired device.
     */
    fun clearOptimizerProfiles(): Boolean? {
        retireDoctorAiRequests()
        return try {
            val request = Request.Builder()
                .url("$baseUrl/optimizer/profiles/clear")
                .post(okhttp3.RequestBody.create(
                    "application/json".toMediaTypeOrNull(),
                    JSONObject().toString()
                ))
                .build()
            executeWithTransientRetry(request).use { response ->
                if (response.code != 200) return null
                val responseJson = JSONObject(response.body?.string() ?: "{}")
                responseJson.optBoolean("cleared", false)
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Optimizer profiles clear failed: ${errorMessage(e)}")
            null
        }
    }

    /**
     * Launch a game via the Polaris API.
     */
    fun launchGame(gameId: String, displayWidth: Int = 0, displayHeight: Int = 0, displayFps: Int = 0): Boolean {
        retireDoctorAiRequests()
        return try {
            val body = org.json.JSONObject().apply {
                put("game_id", gameId)
                if (displayWidth > 0 && displayHeight > 0) {
                    put("client_width", displayWidth)
                    put("client_height", displayHeight)
                    if (displayFps > 0) put("client_fps", displayFps)
                }
            }
            val request = Request.Builder()
                .url("$baseUrl/session/launch")
                .post(okhttp3.RequestBody.create(
                    "application/json".toMediaTypeOrNull(),
                    body.toString()
                ))
                .build()
            execute(request).use { response ->
                response.code == 200
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Game launch failed: ${errorMessage(e)}")
            false
        }
    }

    /**
     * Request that Polaris unlock the current desktop session.
     */
    fun unlockScreen(): Boolean {
        retireDoctorAiRequests()
        return try {
            val request = Request.Builder()
                .url("$webBaseUrl/api/polaris/unlock")
                .post(okhttp3.RequestBody.create(
                    "application/json".toMediaTypeOrNull(),
                    "{}"
                ))
                .build()
            execute(request).use { response ->
                if (response.code != 200) return false

                val body = response.body.string()
                if (body.isBlank()) return false
                parseUnlockResponse(JSONObject(body))
            }
        } catch (e: Exception) {
            LimeLog.warning("Nova: Unlock request failed: ${errorMessage(e)}")
            false
        }
    }
}
