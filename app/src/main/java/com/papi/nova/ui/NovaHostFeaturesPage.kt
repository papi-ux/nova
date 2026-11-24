package com.papi.nova.ui

import android.content.Context
import android.text.format.DateUtils
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.papi.nova.R
import com.papi.nova.hosts.NovaHostCapabilitySnapshot
import com.papi.nova.hosts.NovaHostEvidence
import com.papi.nova.hosts.NovaHostFeature
import com.papi.nova.hosts.NovaHostFeatureState
import com.papi.nova.ui.panel.NovaCommonPage
import com.papi.nova.ui.panel.NovaMenuHeader
import com.papi.nova.ui.panel.NovaMenuItem
import com.papi.nova.ui.panel.NovaPage
import com.papi.nova.ui.panel.NovaTone

/** Extra copy only after the host refused an operation; unknown/allowed reports say nothing. */
internal fun novaHostPermissionRefusalMessage(
    context: Context,
    attempt: Pair<NovaHostEvidence, NovaHostFeature>?,
): String? {
    val (evidence, feature) = attempt ?: return null
    if (evidence.state(feature) != NovaHostFeatureState.NEEDS_PERMISSION) return null
    return context.getString(R.string.nova_host_reason_needs_permission, context.getString(feature.verbRes))
}

/** The Host features row on a host's menu: its value beside the label, its caption and icon. */
internal data class NovaHostFeaturesRow(
    val value: String?,
    val caption: String,
    @param:DrawableRes val iconRes: Int,
)

/**
 * The words on a host menu's Host features row (#348). The most important thing this device has
 * not been given comes first; then pairing, then whether the reply is the PC's own just now or the
 * last one recorded while it was online.
 */
internal fun novaHostFeaturesRow(
    context: Context,
    snapshot: NovaHostCapabilitySnapshot?,
    nowMillis: Long = System.currentTimeMillis(),
): NovaHostFeaturesRow {
    if (snapshot == null) {
        return NovaHostFeaturesRow(null, context.getString(R.string.nova_host_features_caption_unchecked), R.drawable.ic_check)
    }
    snapshot.headline?.let { feature ->
        return NovaHostFeaturesRow(
            value = context.getString(R.string.nova_host_features_value_needs_permission),
            caption = context.getString(R.string.nova_host_features_caption_needs_permission, context.getString(feature.verbRes)),
            iconRes = R.drawable.ic_warning,
        )
    }
    if (!snapshot.evidence.paired) {
        return NovaHostFeaturesRow(
            value = context.getString(R.string.nova_host_features_value_pair),
            caption = context.getString(R.string.nova_host_features_caption_pair),
            iconRes = R.drawable.ic_lock,
        )
    }
    if (!snapshot.fresh) {
        return NovaHostFeaturesRow(
            value = context.getString(R.string.nova_host_features_value_stale),
            caption = context.getString(R.string.nova_host_features_caption_stale, relativeTime(snapshot.observedAtMillis, nowMillis)),
            iconRes = R.drawable.ic_check,
        )
    }
    return NovaHostFeaturesRow(null, context.getString(R.string.nova_host_features_caption), R.drawable.ic_check)
}

/**
 * The page the Host features row opens: one row per group, its state beside it, each opening the
 * sentence that explains it. Without anything reported yet, a notice says so instead.
 */
internal fun novaHostFeaturesPage(
    context: Context,
    hostName: String,
    snapshot: NovaHostCapabilitySnapshot?,
    nowMillis: Long = System.currentTimeMillis(),
): NovaPage {
    val title = context.getString(R.string.nova_host_features_title)
    val close = context.getString(R.string.nova_panel_close)
    if (snapshot == null) {
        return NovaCommonPage.Notice(
            key = PAGE_KEY,
            title = title,
            message = context.getString(R.string.nova_host_features_unchecked_message),
            closeLabel = close,
        )
    }
    val note = if (snapshot.fresh) {
        context.getString(R.string.nova_host_features_fresh_note)
    } else {
        context.getString(R.string.nova_host_features_stale_note, relativeTime(snapshot.observedAtMillis, nowMillis))
    }
    val items = novaHostFeatureGroups.map { group ->
        val message = group.explain(context, snapshot).let { if (snapshot.fresh) it else "$it\n\n$note" }
        NovaMenuItem.Opens(
            key = group.key,
            label = context.getString(group.labelRes),
            value = group.value(context, snapshot),
            page = {
                NovaCommonPage.Notice(
                    key = "$PAGE_KEY-${group.key}",
                    title = context.getString(group.labelRes),
                    message = message,
                    closeLabel = close,
                )
            },
        )
    }
    return NovaCommonPage.Menu(
        key = PAGE_KEY,
        title = title,
        items = items,
        header = NovaMenuHeader(
            title = hostName,
            status = note,
            tone = if (snapshot.fresh) NovaTone.Neutral else NovaTone.Info,
            icon = R.drawable.ic_computer,
        ),
    )
}

internal const val NOVA_HOST_FEATURES_KEY = "host_features"
private const val PAGE_KEY = NOVA_HOST_FEATURES_KEY

/** One row of the page: a single feature, or several shown together, such as the five inputs. */
internal class NovaHostFeatureGroup(
    val key: String,
    @param:StringRes val labelRes: Int,
    val features: List<Pair<NovaHostFeature, Int>>,
) {
    private val single: NovaHostFeature? get() = features.singleOrNull()?.first

    fun value(context: Context, snapshot: NovaHostCapabilitySnapshot): String {
        val states = features.map { snapshot.state(it.first) }.distinct()
        val state = states.singleOrNull()
            ?: return context.getString(R.string.nova_host_state_mixed)
        return context.getString(stateRes(features.first().first, state))
    }

    fun explain(context: Context, snapshot: NovaHostCapabilitySnapshot): String {
        val feature = single
        if (feature != null) return reason(context, feature, snapshot)
        val states = features.map { snapshot.state(it.first) }.distinct()
        states.singleOrNull()?.let { state ->
            if (state == NovaHostFeatureState.NOT_REPORTED) return context.getString(R.string.nova_host_reason_not_reported)
            if (state == NovaHostFeatureState.PAIR_FIRST) return context.getString(R.string.nova_host_reason_pair_first)
        }
        val lines = features.joinToString("\n") { (member, labelRes) ->
            context.getString(
                R.string.nova_host_reason_input_line,
                context.getString(labelRes),
                context.getString(stateRes(member, snapshot.state(member))),
            )
        }
        return if (NovaHostFeatureState.NEEDS_PERMISSION in states) {
            "$lines\n\n" + context.getString(R.string.nova_host_reason_group_needs_permission)
        } else {
            lines
        }
    }

    private fun reason(context: Context, feature: NovaHostFeature, snapshot: NovaHostCapabilitySnapshot): String {
        val state = snapshot.state(feature)
        return when (feature) {
            NovaHostFeature.HOST_COMMANDS -> when (state) {
                NovaHostFeatureState.SUPPORTED ->
                    context.getString(R.string.nova_host_reason_commands_ready, snapshot.evidence.serverCommandCount)
                NovaHostFeatureState.NONE_SET_UP -> context.getString(R.string.nova_host_reason_commands_none)
                NovaHostFeatureState.NOT_REPORTED -> context.getString(R.string.nova_host_reason_commands_not_reported)
                else -> permissionReason(context, feature, state)
            }
            NovaHostFeature.VIRTUAL_DISPLAY -> when (state) {
                NovaHostFeatureState.SUPPORTED -> context.getString(R.string.nova_host_reason_virtual_display_ready)
                NovaHostFeatureState.HOST_SETUP -> context.getString(R.string.nova_host_reason_virtual_display_setup)
                NovaHostFeatureState.NOT_OFFERED -> context.getString(R.string.nova_host_reason_virtual_display_none)
                NovaHostFeatureState.PAIR_FIRST -> context.getString(R.string.nova_host_reason_pair_first)
                else -> context.getString(if (snapshot.evidence.virtualDisplayCapable == true)
                    R.string.nova_host_reason_virtual_display_driver_unknown else R.string.nova_host_reason_virtual_display_not_reported)
            }
            else -> permissionReason(context, feature, state)
        }
    }

    private fun permissionReason(context: Context, feature: NovaHostFeature, state: NovaHostFeatureState): String =
        when (state) {
            NovaHostFeatureState.SUPPORTED -> context.getString(R.string.nova_host_reason_allowed, context.getString(feature.verbRes))
            NovaHostFeatureState.NEEDS_PERMISSION ->
                context.getString(R.string.nova_host_reason_needs_permission, context.getString(feature.verbRes))
            NovaHostFeatureState.PAIR_FIRST -> context.getString(R.string.nova_host_reason_pair_first)
            else -> context.getString(R.string.nova_host_reason_not_reported)
        }
}

/** The page's rows, top to bottom: what a player most often meets first. */
internal val novaHostFeatureGroups: List<NovaHostFeatureGroup> = listOf(
    NovaHostFeatureGroup("launch", R.string.nova_host_feature_launch, listOf(NovaHostFeature.LAUNCH to R.string.nova_host_feature_launch)),
    NovaHostFeatureGroup("watch", R.string.nova_host_feature_watch, listOf(NovaHostFeature.WATCH to R.string.nova_host_feature_watch)),
    NovaHostFeatureGroup("list", R.string.nova_host_feature_list, listOf(NovaHostFeature.LIST_APPS to R.string.nova_host_feature_list)),
    NovaHostFeatureGroup(
        "input",
        R.string.nova_host_feature_input,
        listOf(
            NovaHostFeature.CONTROLLER_INPUT to R.string.nova_host_feature_controller,
            NovaHostFeature.TOUCH_INPUT to R.string.nova_host_feature_touch,
            NovaHostFeature.PEN_INPUT to R.string.nova_host_feature_pen,
            NovaHostFeature.MOUSE_INPUT to R.string.nova_host_feature_mouse,
            NovaHostFeature.KEYBOARD_INPUT to R.string.nova_host_feature_keyboard,
        ),
    ),
    NovaHostFeatureGroup(
        "clipboard",
        R.string.nova_host_feature_clipboard,
        listOf(
            NovaHostFeature.CLIPBOARD_SEND to R.string.nova_host_feature_clipboard_send,
            NovaHostFeature.CLIPBOARD_RECEIVE to R.string.nova_host_feature_clipboard_receive,
        ),
    ),
    NovaHostFeatureGroup("commands", R.string.nova_host_feature_commands, listOf(NovaHostFeature.HOST_COMMANDS to R.string.nova_host_feature_commands)),
    NovaHostFeatureGroup(
        "virtual_display",
        R.string.nova_host_feature_virtual_display,
        listOf(NovaHostFeature.VIRTUAL_DISPLAY to R.string.nova_host_feature_virtual_display),
    ),
)

/** The verb in "hasn't allowed this device to …". */
@get:StringRes
internal val NovaHostFeature.verbRes: Int
    get() = when (this) {
        NovaHostFeature.LAUNCH -> R.string.nova_host_feature_launch_verb
        NovaHostFeature.WATCH -> R.string.nova_host_feature_watch_verb
        NovaHostFeature.LIST_APPS -> R.string.nova_host_feature_list_verb
        NovaHostFeature.HOST_COMMANDS -> R.string.nova_host_feature_commands_verb
        else -> R.string.nova_host_feature_other_verb
    }

@StringRes
private fun stateRes(feature: NovaHostFeature, state: NovaHostFeatureState): Int = when (state) {
    NovaHostFeatureState.SUPPORTED -> if (feature.isPermission && feature != NovaHostFeature.HOST_COMMANDS) {
        R.string.nova_host_state_allowed
    } else {
        R.string.nova_host_state_available
    }
    NovaHostFeatureState.NEEDS_PERMISSION -> R.string.nova_host_state_needs_permission
    NovaHostFeatureState.PAIR_FIRST -> R.string.nova_host_state_pair_first
    NovaHostFeatureState.HOST_SETUP -> R.string.nova_host_state_host_setup
    NovaHostFeatureState.NONE_SET_UP -> R.string.nova_host_state_none_set_up
    NovaHostFeatureState.NOT_OFFERED -> R.string.nova_host_state_not_offered
    NovaHostFeatureState.NOT_REPORTED -> R.string.nova_host_state_not_reported
}

private fun relativeTime(observedAtMillis: Long, nowMillis: Long): String =
    DateUtils.getRelativeTimeSpanString(
        observedAtMillis.coerceAtMost(nowMillis),
        nowMillis,
        DateUtils.MINUTE_IN_MILLIS,
    ).toString()
