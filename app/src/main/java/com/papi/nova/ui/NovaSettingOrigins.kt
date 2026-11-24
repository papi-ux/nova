package com.papi.nova.ui

import android.content.Context
import com.papi.nova.R
import com.papi.nova.manager.StreamSyncManager
import com.papi.nova.network.NetworkLaunchProfileChoice
import com.papi.nova.profiles.ProfilesManager
import com.papi.nova.preferences.NovaSettingsMigration
import com.papi.nova.preferences.NovaStreamSettings
import com.papi.nova.preferences.PreferenceConfiguration
import org.json.JSONObject

/** Read-only labels around the actual settings overlay and trusted launch resolver. */
internal object NovaSettingOrigins {
    data class Field(val label: String, val preferenceKey: String, val requested: String,
        val gameOverride: Boolean = false, val resolvedKey: String? = null, val hostValue: String? = null,
        val meteredDefault: Boolean = false, val deviceAdjusted: Boolean = false)

    /** The original settled host answer for these settings, before any local display/FPS overlay. */
    fun hostAnswer(state: NovaGameDetailOptimizationState, displayed: NetworkLaunchProfileChoice?,
        preflighted: NetworkLaunchProfileChoice?): JSONObject? = state.rawOptimization?.takeIf {
        !state.preflightInFlight && !state.preflightFailed &&
            NetworkLaunchProfileChoice.sameEffectiveProfile(displayed, preflighted) &&
            StreamSyncManager.hasTrustedResolvedProfile(it)
    }

    fun facts(context: Context, choice: NetworkLaunchProfileChoice?, fields: List<Field>,
        optimization: JSONObject?): List<NovaPlaySetupFact> {
        val profiles = ProfilesManager.getInstance()
        val overlay = profiles.getOverlayingSharedPreferences(context, choice?.profileUuid)
        val generated = NovaStreamSettings.generatedPlan(overlay)?.takeIf { it.available }
        val tier = NovaStreamSettings.selected(overlay.all)
        val trusted = StreamSyncManager.hasTrustedResolvedProfile(optimization)
        return fields.map { field ->
            val generatedField = generated != null && field.preferenceKey in GENERATED_KEYS
            val profile = profiles.profileSupplyingPreference(choice?.profileUuid,
                if (generatedField) NovaSettingsMigration.TIER else field.preferenceKey)
            val layer = when {
                profile != null && profile.getUuid().toString() == choice?.profileUuid &&
                    choice?.source == NetworkLaunchProfileChoice.Source.RULE && choice.match != null ->
                    context.getString(R.string.nova_setting_origin_rule, profile.getName(), choice.match.index + 1)
                profile != null -> context.getString(R.string.nova_setting_origin_profile, profile.getName())
                else -> context.getString(R.string.nova_setting_origin_device)
            }
            val source = when {
                field.gameOverride -> context.getString(R.string.nova_setting_origin_game)
                generatedField -> context.getString(R.string.nova_setting_origin_tier,
                    tier.name.lowercase().replaceFirstChar(Char::uppercase), layer)
                else -> layer
            }
            val describedSource = when {
                field.meteredDefault -> context.getString(R.string.nova_setting_origin_metered, source)
                field.deviceAdjusted -> context.getString(R.string.nova_setting_origin_device_adjusted, source)
                else -> source
            }
            val key = field.resolvedKey
            val host = if (trusted && key != null && field.hostValue != null) {
                val qualifier = when {
                    StreamSyncManager.resolvedFieldIsNormalized(optimization, key) == true ->
                        context.getString(R.string.nova_setting_origin_normalized)
                    StreamSyncManager.resolvedFieldIsLocked(optimization, key) == true ->
                        context.getString(R.string.nova_setting_origin_locked)
                    else -> ""
                }
                context.getString(if (field.gameOverride) R.string.nova_setting_origin_host_before_override
                    else R.string.nova_setting_origin_host, field.hostValue, qualifier)
            } else context.getString(R.string.nova_setting_origin_host_unknown)
            NovaPlaySetupFact(key = field.label, value = context.getString(R.string.nova_setting_origin_requested, field.requested),
                detail = context.getString(R.string.nova_setting_origin_detail, describedSource, host))
        }
    }

    private val GENERATED_KEYS = setOf(PreferenceConfiguration.RESOLUTION_PREF_STRING,
        PreferenceConfiguration.FPS_PREF_STRING, PreferenceConfiguration.BITRATE_PREF_STRING, "video_format")
}
