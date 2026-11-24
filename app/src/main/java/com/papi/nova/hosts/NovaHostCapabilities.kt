package com.papi.nova.hosts

import org.json.JSONException
import org.json.JSONObject

/**
 * What one host's serverinfo said about the per-device permissions and optional features this
 * device may use, judged only from the fields the reply carried (#348). A field the host left out
 * stays null; nothing is inferred from the host's name, version or brand, and nothing here decides
 * whether an operation may run. The launch, watch and input paths keep checking what the host
 * says when they run, and a host that reports no permissions keeps Nova's usual behaviour.
 *
 * The idea of supported, unavailable-with-a-reason and unknown, cached per PC so an offline PC can
 * still explain itself, comes from Nightjar (RamazanKara/nightjar, GPL-3.0,
 * app/src/main/java/com/limelight/nvstream/http/HostCapabilities.java and
 * computers/HostCapabilityCache.java at 0659cd2e627e44c5861f287831456cf3ce2d71b9). Nova keeps only
 * the fields its own parser already reads, and no host family.
 *
 * @property paired whether the host said this device is paired when it sent these fields
 * @property permission the host's permission bits for this device, or null when it sent none
 * @property virtualDisplayCapable VirtualDisplayCapable as the host sent it, or null
 * @property virtualDisplayDriverReady VirtualDisplayDriverReady as the host sent it, or null
 * @property serverCommandCount how many ServerCommand entries the host listed
 */
data class NovaHostEvidence(
    val paired: Boolean,
    val permission: Long?,
    val virtualDisplayCapable: Boolean?,
    val virtualDisplayDriverReady: Boolean?,
    val serverCommandCount: Int,
) {
    init {
        require(permission == null || permission in 0..MAX_PERMISSION) { "permission out of range" }
        require(serverCommandCount >= 0) { "negative command count" }
    }

    /** What this host reported about [feature]. */
    fun state(feature: NovaHostFeature): NovaHostFeatureState = if (!paired) {
        NovaHostFeatureState.PAIR_FIRST
    } else when (feature) {
        NovaHostFeature.VIRTUAL_DISPLAY -> when (virtualDisplayCapable) {
            // Apollo-style hosts send it to paired devices only, so an unpaired reply rules nothing out.
            null -> NovaHostFeatureState.NOT_REPORTED
            false -> NovaHostFeatureState.NOT_OFFERED
            true -> when (virtualDisplayDriverReady) {
                false -> NovaHostFeatureState.HOST_SETUP
                true -> NovaHostFeatureState.SUPPORTED
                null -> NovaHostFeatureState.NOT_REPORTED
            }
        }
        NovaHostFeature.HOST_COMMANDS -> {
            val bits = permission
            when {
                bits == null -> if (serverCommandCount > 0) {
                    NovaHostFeatureState.SUPPORTED
                } else {
                    NovaHostFeatureState.NOT_REPORTED
                }
                (bits and feature.permissionMask) == 0L -> NovaHostFeatureState.NEEDS_PERMISSION
                serverCommandCount == 0 -> NovaHostFeatureState.NONE_SET_UP
                else -> NovaHostFeatureState.SUPPORTED
            }
        }
        else -> {
            val bits = permission
            when {
                bits == null -> NovaHostFeatureState.NOT_REPORTED
                (bits and feature.permissionMask) != 0L -> NovaHostFeatureState.SUPPORTED
                else -> NovaHostFeatureState.NEEDS_PERMISSION
            }
        }
    }

    internal fun toJson(): JSONObject = JSONObject().apply {
        put("paired", paired)
        put("commands", serverCommandCount)
        permission?.let { put("permission", it) }
        virtualDisplayCapable?.let { put("vdCapable", it) }
        virtualDisplayDriverReady?.let { put("vdDriverReady", it) }
    }

    companion object {
        /** The highest value a 32-bit permission field can hold. */
        const val MAX_PERMISSION = 0xFFFFFFFFL

        /** The host's own words, one field at a time; see [NovaHostEvidence]. */
        @JvmStatic
        fun fromServerInfoFields(
            paired: Boolean,
            permission: String?,
            virtualDisplayCapable: String?,
            virtualDisplayDriverReady: String?,
            serverCommands: List<String>?,
        ) = NovaHostEvidence(
            paired = paired,
            permission = parsePermission(permission),
            virtualDisplayCapable = parseFlag(virtualDisplayCapable),
            virtualDisplayDriverReady = parseFlag(virtualDisplayDriverReady),
            serverCommandCount = serverCommands.orEmpty().count { it.isNotBlank() },
        )

        /** A decimal 32-bit value; anything else reads as not reported. */
        internal fun parsePermission(raw: String?): Long? =
            raw?.trim()?.toLongOrNull()?.takeIf { it in 0..MAX_PERMISSION }

        /** "1"/"true" and "0"/"false"; anything else reads as not reported. */
        internal fun parseFlag(raw: String?): Boolean? = when (raw?.trim()?.lowercase()) {
            "1", "true" -> true
            "0", "false" -> false
            else -> null
        }

        /** Stored evidence, or null for anything missing, damaged or out of range. */
        internal fun fromJson(json: JSONObject?): NovaHostEvidence? {
            if (json == null) return null
            return try {
                NovaHostEvidence(
                    paired = json.getBoolean("paired"),
                    permission = if (json.has("permission")) json.getLong("permission") else null,
                    virtualDisplayCapable = if (json.has("vdCapable")) json.getBoolean("vdCapable") else null,
                    virtualDisplayDriverReady = if (json.has("vdDriverReady")) json.getBoolean("vdDriverReady") else null,
                    serverCommandCount = json.getInt("commands"),
                )
            } catch (_: JSONException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

/**
 * Something a host may allow this device or offer it. The masks are the permission bits of
 * Apollo's PERM enum, quoted in ComputerDetails: viewing streams is granted by view or launch,
 * launching only by launch.
 */
enum class NovaHostFeature(val permissionMask: Long) {
    LAUNCH(1L shl 26),
    WATCH((1L shl 25) or (1L shl 26)),
    LIST_APPS(1L shl 24),
    CONTROLLER_INPUT(1L shl 8),
    TOUCH_INPUT(1L shl 9),
    PEN_INPUT(1L shl 10),
    MOUSE_INPUT(1L shl 11),
    KEYBOARD_INPUT(1L shl 12),
    CLIPBOARD_SEND(1L shl 16),
    CLIPBOARD_RECEIVE(1L shl 17),
    HOST_COMMANDS(1L shl 20),
    VIRTUAL_DISPLAY(0L),
    ;

    /** Whether this feature is a per-device permission rather than something the host has or lacks. */
    val isPermission: Boolean get() = this != VIRTUAL_DISPLAY
}

/** How a host's reply leaves a feature for this device. */
enum class NovaHostFeatureState {
    /** Allowed, or offered and ready. */
    SUPPORTED,

    /** The host reports the permission and has not given it to this device. */
    NEEDS_PERMISSION,

    /** The host only answers for paired devices. */
    PAIR_FIRST,

    /** The host offers it but reports that its own setup is not ready, such as its display driver. */
    HOST_SETUP,

    /** Allowed, but the host lists nothing to use it with. */
    NONE_SET_UP,

    /** The host reports that it does not offer it. */
    NOT_OFFERED,

    /** The host did not say; Nova keeps its usual behaviour. */
    NOT_REPORTED,
}

/**
 * The evidence a host menu shows, with where it came from: this poll's reply ([fresh]), or the
 * reply last recorded for this paired host while it was online. A snapshot describes; it never
 * allows or refuses anything.
 *
 * @property observedAtMillis when the evidence was recorded, wall clock
 */
data class NovaHostCapabilitySnapshot(
    val evidence: NovaHostEvidence,
    val fresh: Boolean,
    val observedAtMillis: Long,
) {
    fun state(feature: NovaHostFeature): NovaHostFeatureState = evidence.state(feature)

    /**
     * The one limitation worth naming on the host's menu row: the first of launching, watching and
     * seeing the game list that this device has not been given. Null when none is withheld.
     */
    val headline: NovaHostFeature?
        get() = HEADLINE_ORDER.firstOrNull { state(it) == NovaHostFeatureState.NEEDS_PERMISSION }

    companion object {
        private val HEADLINE_ORDER = listOf(NovaHostFeature.LAUNCH, NovaHostFeature.WATCH, NovaHostFeature.LIST_APPS)
    }
}
