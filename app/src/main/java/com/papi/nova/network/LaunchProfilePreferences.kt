package com.papi.nova.network

import android.content.Context
import com.papi.nova.preferences.NovaStreamSettings
import com.papi.nova.preferences.NovaTier
import com.papi.nova.preferences.PreferenceConfiguration
import com.papi.nova.profiles.ProfilesManager

/** Read the settings a launch and its preview use, without changing durable profile selection. */
object LaunchProfilePreferences {
    /** A saved picture mode is a one-launch request. Stability still lets Polaris choose a conservative mode. */
    fun locksDisplay(profileUuid: String?, tuning: String): Boolean {
        val options = ProfilesManager.getInstance().getProfile(profileUuid)?.getOptions() ?: return false
        return !tuning.equals("stability", ignoreCase = true) &&
            (PreferenceConfiguration.RESOLUTION_PREF_STRING in options || PreferenceConfiguration.FPS_PREF_STRING in options ||
                PreferenceConfiguration.LEGACY_RES_FPS_PREF_STRING in options || NovaStreamSettings.selected(options) != NovaTier.CUSTOM)
    }

    @JvmStatic
    fun read(context: Context, profileUuid: String?): PreferenceConfiguration =
        PreferenceConfiguration.readPreferences(context,
            ProfilesManager.getInstance().getOverlayingSharedPreferences(context, profileUuid))
}
