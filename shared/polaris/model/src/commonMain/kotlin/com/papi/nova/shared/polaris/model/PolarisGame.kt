package com.papi.nova.shared.polaris.model

import com.papi.nova.shared.polaris.contract.PolarisV1
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PolarisGame(
    @SerialName(PolarisV1.Game.ID) val id: String = "",
    @SerialName(PolarisV1.Game.APP_ID) val appId: Int = 0,
    @SerialName(PolarisV1.Game.NAME) val name: String = "",
    @SerialName(PolarisV1.Game.SOURCE) val source: String = "other",
    @SerialName("launcher_source") val launcherSource: String = source,
    @SerialName("launcher_detail") val launcherDetail: String = "",
    @SerialName(PolarisV1.Game.PLATFORM) val platform: String = "unknown",
    @SerialName(PolarisV1.Game.RUNTIME) val runtime: String = "unknown",
    @SerialName(PolarisV1.Game.PLATFORM_LABEL) val platformLabelFromServer: String = "",
    @SerialName(PolarisV1.Game.RUNTIME_LABEL) val runtimeLabelFromServer: String = "",
    @SerialName(PolarisV1.Game.STEAM_APPID) val steamAppid: String = "",
    @SerialName(PolarisV1.Game.CATEGORY) val category: String = "",
    @SerialName(PolarisV1.Game.INSTALLED) val installed: Boolean = true,
    @SerialName(PolarisV1.Game.COVER_URL) val coverUrl: String = "",
    @SerialName(PolarisV1.Game.GENRES) val genres: List<String> = emptyList(),
    @SerialName(PolarisV1.Game.LAST_LAUNCHED) val lastLaunched: Long = 0,
    @SerialName(PolarisV1.Game.MANGOHUD) val mangohud: Boolean = false,
    @SerialName(PolarisV1.Game.HDR_SUPPORTED) val hdrSupported: Boolean = false,
    @SerialName(PolarisV1.Game.LAUNCH_MODE) val launchMode: LaunchModeContract? = null,
    @SerialName(PolarisV1.Game.STEAM_LAUNCH) val steamLaunch: SteamLaunchContract? = null,
    @SerialName(PolarisV1.Game.DISPLAY_PLANNER) val displayPlanner: DisplayPlannerContract? = null,
    @SerialName(PolarisV1.Game.ARTWORK) val artwork: ArtworkManifest? = null,
    /**
     * How long the owning launcher says this has been played, or null when none can say.
     *
     * Null rather than zero: a game nobody has played and a game no launcher owns are
     * different answers, and only one of them should read "Not started".
     *
     * Last in the list on purpose. Sixteen places build this positionally, so a field
     * inserted beside lastLaunched where it reads best would silently shift every one of
     * them. Serialisation is by name, so position costs nothing here.
     */
    @SerialName(PolarisV1.Game.PLAY_TIME) val playTime: PlayTime? = null,
    /** Completion estimates, or null when the host's dataset has nothing for this game. */
    @SerialName(PolarisV1.Game.BEAT_TIME) val beatTime: BeatTime? = null,
    @SerialName(PolarisV1.SpaceLibraryGame.SPACE) val space: SpaceContext? = null,
    /**
     * Steam Big Picture on the host's desktop, as the host marks it, so Play Setup can pair it
     * with a Space's Big Picture. False from a host that does not send the mark. Added last so
     * no positional caller shifts, as [playTime] explains.
     */
    @SerialName(PolarisV1.Game.STEAM_BIG_PICTURE) val steamBigPicture: Boolean = false,
    @SerialName(PolarisV1.Game.STEAM_LIFECYCLE) val steamLifecycle: SteamLifecycle? = null,
    @SerialName(PolarisV1.Game.POSTER_AVAILABLE) val posterAvailable: Boolean? = null,
) {
    @Serializable
    data class SteamLifecycle(
        @SerialName("keep_in_host_virtual_display") val keepVirtual: Boolean,
        @SerialName("keep_in_desktop_display") val keepMirror: Boolean,
    ) {
        fun keep(mode: String): Boolean = when (mode) {
            MODE_HOST_VIRTUAL_DISPLAY -> keepVirtual
            MODE_DESKTOP_DISPLAY -> keepMirror
            else -> false
        }
    }

    @Serializable
    data class SpaceContext(val id: String, val name: String, val target: String)

    @Serializable
    data class ArtworkManifest(
        @SerialName("version") val version: Int = 1,
        @SerialName("revision") val revision: String = "",
        @SerialName("state") val state: String = "partial",
        @SerialName("match") val match: ArtworkMatch? = null,
        @SerialName("cached_at") val cachedAt: Long = 0,
        @SerialName("assets") val assets: ArtworkAssets = ArtworkAssets(),
        @SerialName("override") val override: ArtworkOverride? = null
    ) {
        fun asset(kind: String): ArtworkAsset? = assets.asset(kind)
    }

    /**
     * What the host's dataset says about finishing this game.
     *
     * Every figure is optional on its own: a catalogue that knows the main story but not
     * the completionist run should say so rather than pad the gap with a zero.
     */
    @Serializable
    data class BeatTime(
        @SerialName("main_seconds") val mainSeconds: Long = 0,
        @SerialName("extras_seconds") val extrasSeconds: Long = 0,
        @SerialName("completionist_seconds") val completionistSeconds: Long = 0,
        @SerialName("matched_name") val matchedName: String = "",
        @SerialName("url") val url: String = "",
        @SerialName("cached_at") val cachedAt: Long = 0
    ) {
        /** The bar's full width, falling back through what is actually known. */
        val longestSeconds: Long
            get() = maxOf(completionistSeconds, extrasSeconds, mainSeconds)
    }

    /** What a launcher says about time spent, normalised to seconds before it travels. */
    @Serializable
    data class PlayTime(
        @SerialName("seconds") val seconds: Long = 0,
        @SerialName("source") val source: String = "",
        @SerialName("read_at") val readAt: Long = 0
    )

    @Serializable
    data class ArtworkMatch(
        @SerialName("source") val source: String = "",
        @SerialName("provider_game_id") val providerGameId: String = "",
        @SerialName("title") val title: String = "",
        @SerialName("confidence") val confidence: Double = 0.0,
        @SerialName("manual") val manual: Boolean = false
    )

    @Serializable
    data class ArtworkOverride(
        @SerialName("active") val active: Boolean = false,
        @SerialName("kinds") val kinds: List<String> = emptyList(),
        @SerialName("logo_transform") val logoTransform: ArtworkLogoTransform? = null
    )

    @Serializable
    data class ArtworkLogoTransform(
        @SerialName("x") val x: Double = 0.5,
        @SerialName("y") val y: Double = 0.5,
        @SerialName("scale") val scale: Double = 1.0
    )

    @Serializable
    data class ArtworkAssets(
        @SerialName("poster") val poster: ArtworkAsset? = null,
        @SerialName("hero") val hero: ArtworkAsset? = null,
        @SerialName("logo") val logo: ArtworkAsset? = null,
        @SerialName("icon") val icon: ArtworkAsset? = null,
        @SerialName("screenshots") val screenshots: List<ArtworkAsset> = emptyList(),
        @SerialName("trailer") val trailer: ArtworkAsset? = null
    ) {
        fun asset(kind: String): ArtworkAsset? = when (kind.trim().lowercase()) {
            ARTWORK_KIND_POSTER -> poster
            ARTWORK_KIND_HERO -> hero
            ARTWORK_KIND_LOGO -> logo
            ARTWORK_KIND_ICON -> icon
            ARTWORK_KIND_TRAILER -> trailer
            else -> null
        }?.takeIf { it.url.isNotBlank() }
    }

    @Serializable
    data class ArtworkAsset(
        @SerialName("url") val url: String = "",
        @SerialName("source") val source: String = "",
        @SerialName("mime_type") val mimeType: String = "",
        @SerialName("cached") val cached: Boolean = false
    )

    @Serializable
    data class DisplayPlannerContract(
        @SerialName(PolarisV1.DisplayPlanner.AVAILABLE) val available: Boolean = false,
        @SerialName(PolarisV1.DisplayPlanner.SOURCE_MODE) val sourceMode: String = "",
        @SerialName(PolarisV1.DisplayPlanner.SOURCE_ASPECT_RATIO) val sourceAspectRatio: String = "",
        @SerialName(PolarisV1.DisplayPlanner.SOURCE_FPS) val sourceFps: Double = 0.0,
        @SerialName(PolarisV1.DisplayPlanner.RECOMMENDED_ID) val recommendedId: String = "",
        @SerialName(PolarisV1.DisplayPlanner.RECOMMENDED_TITLE) val recommendedTitle: String = "",
        @SerialName(PolarisV1.DisplayPlanner.RECOMMENDED_MODE) val recommendedMode: String = "",
        @SerialName(PolarisV1.DisplayPlanner.CHOICES) val choices: List<DisplayPlannerChoice> = emptyList(),
        @SerialName(PolarisV1.DisplayPlanner.ADVANCED_SCALE_FACTORS) val advancedScaleFactors: List<DisplayPlannerScaleChoice> = emptyList()
    )

    @Serializable
    data class DisplayPlannerChoice(
        @SerialName(PolarisV1.DisplayPlannerChoice.ID) val id: String = "",
        @SerialName(PolarisV1.DisplayPlannerChoice.TITLE) val title: String = "",
        @SerialName(PolarisV1.DisplayPlannerChoice.INTENT) val intent: String = "",
        @SerialName(PolarisV1.DisplayPlannerChoice.TARGET_MODE) val targetMode: String = "",
        @SerialName(PolarisV1.DisplayPlannerChoice.BADGE) val badge: String = "",
        @SerialName(PolarisV1.DisplayPlannerChoice.REASON) val reason: String = "",
        @SerialName(PolarisV1.DisplayPlannerChoice.ADVANCED) val advanced: Boolean = false,
        @SerialName(PolarisV1.DisplayPlannerChoice.CUSTOM) val custom: Boolean = false,
        @SerialName(PolarisV1.DisplayPlannerChoice.SAFE) val safe: Boolean = true,
        @SerialName(PolarisV1.DisplayPlannerChoice.HIDDEN) val hidden: Boolean = false,
        @SerialName(PolarisV1.DisplayPlannerChoice.SCALE_FACTOR) val scaleFactor: Double = 1.0,
        @SerialName(PolarisV1.DisplayPlannerChoice.ASPECT_RATIO) val aspectRatio: String = ""
    )

    @Serializable
    data class DisplayPlannerScaleChoice(
        @SerialName(PolarisV1.DisplayPlannerScaleChoice.SCALE_FACTOR) val scaleFactor: Double = 1.0,
        @SerialName(PolarisV1.DisplayPlannerScaleChoice.LABEL) val label: String = "",
        @SerialName(PolarisV1.DisplayPlannerScaleChoice.TARGET_MODE) val targetMode: String = "",
        @SerialName(PolarisV1.DisplayPlannerScaleChoice.SAFE) val safe: Boolean = true
    )
    @Serializable
    data class LaunchModeContract(
        @SerialName(PolarisV1.LaunchMode.PREFERRED_MODE) val preferredMode: String = "",
        @SerialName(PolarisV1.LaunchMode.RECOMMENDED_MODE) val recommendedMode: String = "",
        @SerialName(PolarisV1.LaunchMode.ALLOWED_MODES) val allowedModes: List<String> = emptyList(),
        @SerialName(PolarisV1.LaunchMode.MODE_REASON) val modeReason: String = "",
        /**
         * Whether this entry takes the host's configured display when nobody chose for it.
         *
         * The Desktop entry does not: it is the desktop, so mirroring is its own answer rather than
         * a preference inherited from however the host prefers to run games. Defaults true, which is
         * both what every other entry wants and what a host too old to say anything meant.
         */
        @SerialName(PolarisV1.LaunchMode.FOLLOWS_HOST_DEFAULT) val followsHostDefault: Boolean = true,
        /** Null means an older host. Explicit values retain the host's canonical spelling. */
        @SerialName(PolarisV1.LaunchMode.LAUNCH_AS) val launchAs: String? = null,
        @SerialName(PolarisV1.LaunchMode.LAUNCH_AS_AVAILABLE) val launchAsAvailable: Boolean? = null,
        @SerialName(PolarisV1.LaunchMode.LAUNCH_AS_UNAVAILABLE_REASON) val launchAsUnavailableReason: String = ""
    ) {
        fun allows(mode: String): Boolean = normalizeLaunchModes(allowedModes).contains(normalizeLaunchMode(mode))

        val hasKnownLaunchAs: Boolean get() = launchAs in listOf(
            "host_default", MODE_HEADLESS_STREAM, MODE_HOST_VIRTUAL_DISPLAY, MODE_DESKTOP_DISPLAY,
            MODE_DESKTOP_TAKEOVER, MODE_WINDOWED_STREAM, MODE_GAMESCOPE_STREAM,
        )
        val followsEffectiveHostDefault: Boolean
            get() = if (launchAs == null) followsHostDefault else launchAs == "host_default"
        val fixedLaunchMode: String?
            get() = launchAs?.takeUnless { it == "host_default" || it == MODE_DESKTOP_DISPLAY }
        val launchAsRefusalReason: String
            get() = if (launchAs != null && (!hasKnownLaunchAs || launchAsAvailable != true)) {
                launchAsUnavailableReason.ifBlank { "Polaris cannot run this app's Launch As mode." }
            } else ""
    }

    @Serializable
    data class SteamLaunchContract(
        @SerialName(PolarisV1.SteamLaunch.AVAILABLE) val available: Boolean = false,
        @SerialName(PolarisV1.SteamLaunch.MODE) val mode: String = "direct",
        @SerialName(PolarisV1.SteamLaunch.RECOMMENDED_MODE) val recommendedMode: String = "direct",
        @SerialName(PolarisV1.SteamLaunch.ALLOWED_MODES) val allowedModes: List<String> = emptyList(),
        @SerialName(PolarisV1.SteamLaunch.MODE_REASON) val modeReason: String = ""
    ) {
        fun allows(mode: String): Boolean = allowedModes.contains(normalizeMode(mode))

        companion object {
            fun normalizeMode(mode: String): String {
                return when (mode.trim().lowercase()) {
                    "big-picture", "big_picture", "bigpicture", "gamepadui" -> "big-picture"
                    else -> "direct"
                }
            }
        }
    }

    @Serializable
    data class LaunchModeChoice(
        val preferredMode: String = "",
        val recommendedMode: String = "",
        val headlessAllowed: Boolean = true,
        val virtualDisplayAllowed: Boolean = true,
        val virtualDisplayUnavailable: Boolean = false,
        val virtualDisplayUnavailableReason: String = "",
        val hostDefaultMode: String = "",
        val hostModeReason: String = ""
    )

    val isSteamBigPicture: Boolean get() = name.equals("Steam Big Picture", ignoreCase = true)
    val effectiveSource: String get() = launcherSource.ifBlank { source }
    val isSteamGame: Boolean get() = effectiveSource.equals("steam", ignoreCase = true) || steamAppid.isNotBlank()
    val isProtonGame: Boolean get() = runtime.equals("proton", ignoreCase = true) || (runtime.equals("unknown", ignoreCase = true) && effectiveSource.equals("steam", ignoreCase = true) && steamAppid.isNotEmpty())
    val hasMangoHudCompatibilityRisk: Boolean get() = isSteamBigPicture || isProtonGame
    val supportsSteamLaunchMode: Boolean get() = isSteamGame && steamLaunch?.available == true
    val steamLaunchMode: String get() = steamLaunch?.mode ?: "direct"
    val steamLaunchUsesBigPicture: Boolean get() = steamLaunchMode == "big-picture"
    fun artworkAsset(kind: String): ArtworkAsset? = artwork?.asset(kind)
    val posterArtwork: ArtworkAsset? get() = artworkAsset(ARTWORK_KIND_POSTER)
    val heroArtwork: ArtworkAsset? get() = artworkAsset(ARTWORK_KIND_HERO)
    val logoArtwork: ArtworkAsset? get() = artworkAsset(ARTWORK_KIND_LOGO)
    val iconArtwork: ArtworkAsset? get() = artworkAsset(ARTWORK_KIND_ICON)
    val screenshotArtwork: List<ArtworkAsset> get() = artwork?.assets?.screenshots.orEmpty().filter { it.url.isNotBlank() }
    val trailerArtwork: ArtworkAsset? get() = artworkAsset(ARTWORK_KIND_TRAILER)

    val categoryLabel: String get() = when (category) {
        "fast_action" -> "Action"
        "cinematic" -> "Cinematic"
        "desktop" -> "Desktop"
        "vr" -> "VR"
        else -> ""
    }
    val sourceLabel: String get() = when (effectiveSource) {
        "steam" -> "Steam"
        "lutris" -> "Lutris"
        "heroic" -> "Heroic"
        "manual" -> "Manual"
        "emulator" -> "Emulator"
        else -> ""
    }
    val platformLabel: String get() = platformLabelFromServer.ifBlank {
        when (platform) {
            "linux" -> "Linux"
            "windows" -> "Windows"
            "macos" -> "macOS"
            else -> ""
        }
    }
    val runtimeLabel: String get() = runtimeLabelFromServer.ifBlank {
        when (runtime) {
            "native" -> "Native"
            "proton" -> "Proton"
            "wine" -> "Wine"
            "steam" -> "Steam"
            "umu" -> "UMU"
            else -> ""
        }
    }
    val sourceRuntimeLabel: String get() {
        val parts = mutableListOf<String>()
        if (sourceLabel.isNotEmpty()) parts += sourceLabel
        if (platformLabel.isNotEmpty()) parts += platformLabel
        if (runtimeLabel.isNotEmpty() && !parts.any { it.equals(runtimeLabel, ignoreCase = true) }) parts += runtimeLabel
        return parts.joinToString(" · ")
    }

    companion object {
        const val ARTWORK_KIND_POSTER = "poster"
        const val ARTWORK_KIND_HERO = "hero"
        const val ARTWORK_KIND_LOGO = "logo"
        const val ARTWORK_KIND_ICON = "icon"
        const val ARTWORK_KIND_SCREENSHOT = "screenshot"
        const val ARTWORK_KIND_TRAILER = "trailer"

        // Canonical stream-path ids, matching Polaris' stream_path registry. The
        // legacy 2-value vocabulary ("headless"/"virtual_display") collapsed every
        // server mode into a pair at parse time; canonical ids preserve what the
        // host actually said while still mapping the old aliases forward.
        const val MODE_HEADLESS_STREAM = "headless_stream"
        const val MODE_HOST_VIRTUAL_DISPLAY = "host_virtual_display"
        const val MODE_DESKTOP_DISPLAY = "desktop_display"
        const val MODE_DESKTOP_TAKEOVER = "desktop_takeover"
        const val MODE_WINDOWED_STREAM = "windowed_stream"
        const val MODE_GAMESCOPE_STREAM = "gamescope_stream"
        const val MODE_HEADLESS_DONGLE = "headless_dongle"

        fun normalizeLaunchMode(mode: String): String {
            return when (val key = mode.trim().lowercase()) {
                "headless", MODE_HEADLESS_STREAM -> MODE_HEADLESS_STREAM
                "virtual_display", MODE_HOST_VIRTUAL_DISPLAY -> MODE_HOST_VIRTUAL_DISPLAY
                "host_display", MODE_DESKTOP_DISPLAY -> MODE_DESKTOP_DISPLAY
                else -> key
            }
        }

        fun normalizeLaunchModes(modes: List<String>, defaultWhenEmpty: Boolean = false): List<String> {
            val normalizedModes = linkedSetOf<String>()
            modes.map { normalizeLaunchMode(it) }.filter { it.isNotBlank() }.forEach { normalizedModes.add(it) }
            if (defaultWhenEmpty && normalizedModes.isEmpty()) {
                normalizedModes.add(MODE_HEADLESS_STREAM)
                normalizedModes.add(MODE_HOST_VIRTUAL_DISPLAY)
            }
            return normalizedModes.toList()
        }

        fun resolveLaunchMode(mode: String, headlessAllowed: Boolean, virtualDisplayAllowed: Boolean): String {
            return when (val key = normalizeLaunchMode(mode)) {
                MODE_HOST_VIRTUAL_DISPLAY -> when {
                    virtualDisplayAllowed -> MODE_HOST_VIRTUAL_DISPLAY
                    headlessAllowed -> MODE_HEADLESS_STREAM
                    else -> ""
                }
                // Canonical non-pair ids stay themselves: their availability is
                // gated by the host catalog, not by the legacy boolean pair.
                MODE_DESKTOP_DISPLAY, MODE_DESKTOP_TAKEOVER, MODE_WINDOWED_STREAM,
                MODE_GAMESCOPE_STREAM, MODE_HEADLESS_DONGLE -> key
                else -> when {
                    headlessAllowed -> MODE_HEADLESS_STREAM
                    virtualDisplayAllowed -> MODE_HOST_VIRTUAL_DISPLAY
                    else -> ""
                }
            }
        }
    }
}
