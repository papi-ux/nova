package com.papi.nova.ui

import android.content.Context
import com.papi.nova.R
import com.papi.nova.diagnostics.NovaNetworkEvidence

/** Link facts only; link rates are not speed tests and a repetition is not a cause. */
internal object NovaNetworkEvidenceText {
    private fun age(context: Context, ms: Long?): String = when {
        ms == null -> context.getString(R.string.nova_recap_unknown)
        ms < 60_000 -> context.getString(R.string.nova_link_age_seconds, ms / 1000)
        else -> context.getString(R.string.nova_link_age_minutes, ms / 60_000, ms / 1000 % 60)
    }
    fun describe(context: Context, value: NovaNetworkEvidence.Snapshot?): String = buildString {
        val unknown = context.getString(R.string.nova_recap_unknown)
        val wifi = value?.wifi
        if (wifi == null) appendLine(context.getString(R.string.nova_link_unavailable)) else {
            appendLine(context.getString(R.string.nova_link_wifi,
                wifi.signalDbm?.toString() ?: unknown, wifi.frequencyMhz?.toString() ?: unknown,
                wifi.standard ?: unknown, age(context, value?.wifiAgeMs)))
            appendLine(context.getString(R.string.nova_link_rates,
                wifi.linkMbps?.toString() ?: unknown, wifi.txLinkMbps?.toString() ?: unknown,
                wifi.rxLinkMbps?.toString() ?: unknown))
        }
        value?.repeatedVideoLoss?.let {
            appendLine(context.getString(R.string.nova_link_repeated_loss, it.bursts, it.periodMs / 1000,
                age(context, it.ageMs)))
            if (wifi != null) appendLine(context.getString(R.string.nova_link_wifi_comparison))
        } ?: appendLine(context.getString(R.string.nova_link_no_pattern))
        append(context.getString(R.string.nova_link_evidence_limit))
    }
}
