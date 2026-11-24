package com.papi.nova.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModelProvider
import com.papi.nova.R
import com.papi.nova.launcherexport.NovaLauncherConfigResult
import com.papi.nova.launcherexport.NovaLauncherExportStop
import com.papi.nova.launcherexport.NovaLauncherExportUiState
import com.papi.nova.launcherexport.NovaLauncherExportViewModel
import com.papi.nova.launcherexport.NovaLauncherFolderRole
import com.papi.nova.launcherexport.NovaLauncherTarget
import com.papi.nova.shared.polaris.model.PolarisGame
import com.papi.nova.ui.compose.LocalNovaComposeColors
import com.papi.nova.ui.panel.NovaAction
import com.papi.nova.ui.panel.NovaCommonPage
import com.papi.nova.ui.panel.NovaOption
import com.papi.nova.ui.panel.NovaPage
import com.papi.nova.ui.panel.NovaPanelMetrics
import com.papi.nova.ui.panel.NovaRow
import com.papi.nova.ui.panel.NovaRowTrailing
import com.papi.nova.ui.panel.novaSurfaces
import kotlinx.coroutines.flow.StateFlow

/** What the Launchers rows in Library Options do. Pages are built when pushed. */
internal class NovaLauncherExportActions(
    val launcherPage: () -> NovaPage,
    val setupPage: () -> NovaPage,
    val onUpdate: () -> Unit,
    /** Picks the folder again for the launcher the rows are about, not whichever one ran last. */
    val onPickFolder: (NovaLauncherTarget) -> Unit,
    val onCancel: () -> Unit,
)

/**
 * The library's games in Android launchers, as rows under Artwork with the same lifecycle: what it
 * does, where it is, and what to do next. The folder comes from the system picker; Nova never asks
 * for storage permission.
 */
internal fun LazyListScope.novaLauncherExportRows(
    state: NovaLauncherExportUiState,
    actions: NovaLauncherExportActions,
    push: (() -> NovaPage) -> Unit,
) {
    when (state) {
        NovaLauncherExportUiState.Idle -> item(key = "launchers-start", contentType = "row") {
            NovaRow(
                title = stringResource(R.string.nova_launcher_export_start),
                caption = stringResource(R.string.nova_launcher_export_start_hint),
                trailing = NovaRowTrailing.Opens,
                onClick = { push(actions.launcherPage) },
            )
        }
        is NovaLauncherExportUiState.Running -> {
            item(key = "launchers-progress", contentType = "status") {
                Column(verticalArrangement = Arrangement.spacedBy(NovaPanelMetrics.SpaceSm)) {
                    NovaPanelStatusText(
                        caption = stringResource(
                            R.string.nova_launcher_export_running,
                            (state.completed + 1).coerceAtMost(state.total),
                            state.total,
                            state.hostName,
                        ),
                    )
                    val colors = LocalNovaComposeColors.current
                    LinearProgressIndicator(
                        progress = { if (state.total == 0) 0f else (state.completed.toFloat() / state.total).coerceIn(0f, 1f) },
                        color = colors.accent,
                        trackColor = colors.divider,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = NovaPanelMetrics.SpaceMd),
                    )
                }
            }
            item(key = "launchers-cancel", contentType = "row") {
                if (state.cancelling) {
                    NovaPanelStatusText(caption = stringResource(R.string.nova_launcher_export_cancelling))
                } else {
                    NovaRow(
                        title = stringResource(R.string.nova_launcher_export_cancel),
                        caption = stringResource(R.string.nova_launcher_export_cancel_hint),
                        onClick = actions.onCancel,
                    )
                }
            }
        }
        is NovaLauncherExportUiState.Finished -> {
            val report = state.report
            item(key = "launchers-summary", contentType = "status") {
                val lines = buildList {
                    add(
                        if (report.cancelled) {
                            stringResource(R.string.nova_launcher_export_cancelled, report.processed)
                        } else {
                            stringResource(
                                R.string.nova_launcher_export_summary,
                                report.added,
                                report.updated,
                                report.unchanged,
                                report.failures.size,
                            )
                        },
                    )
                    if (report.failures.isNotEmpty()) {
                        val shown = report.failures.take(3).joinToString(", ") { it.gameName }
                        val names = if (report.failures.size > 3) {
                            stringResource(R.string.nova_launcher_export_failed_more, shown, report.failures.size - 3)
                        } else {
                            shown
                        }
                        add(stringResource(R.string.nova_launcher_export_failed_names, names))
                    }
                    report.problem?.let { add(stringResource(stopMessage(NovaLauncherExportStop.of(it)))) }
                    if (report.target.writesArtwork && (report.coversWritten > 0 || report.coversKept > 0)) {
                        add(stringResource(R.string.nova_launcher_export_covers, report.coversWritten, report.coversKept))
                    }
                    when (val config = report.config) {
                        is NovaLauncherConfigResult.Refused -> add(stringResource(R.string.nova_launcher_export_config_refused, config.file))
                        is NovaLauncherConfigResult.Failed -> add(
                            stringResource(R.string.nova_launcher_export_config_failed, config.file ?: report.target.label),
                        )
                        else -> if (report.target == NovaLauncherTarget.ES_DE && !state.esDeLinked) {
                            add(stringResource(R.string.nova_launcher_export_esde_unlinked))
                        }
                    }
                    if (state.skipped > 0) add(stringResource(R.string.nova_launcher_export_skipped, state.skipped))
                }
                NovaPanelStatusText(caption = lines.joinToString("\n"), announce = true)
            }
            item(key = "launchers-setup", contentType = "row") {
                NovaRow(
                    title = stringResource(R.string.nova_launcher_export_setup),
                    caption = stringResource(R.string.nova_launcher_export_setup_hint, report.target.label, state.folderLabel),
                    trailing = NovaRowTrailing.Opens,
                    onClick = { push(actions.setupPage) },
                )
            }
            if (report.problem != null) {
                item(key = "launchers-pick", contentType = "row") { PickFolderRow(actions, report.target) }
            } else {
                item(key = "launchers-update", contentType = "row") {
                    NovaRow(
                        title = stringResource(R.string.nova_launcher_export_update),
                        caption = stringResource(R.string.nova_launcher_export_update_hint, state.folderLabel),
                        onClick = actions.onUpdate,
                    )
                }
            }
            item(key = "launchers-another", contentType = "row") {
                NovaRow(
                    title = stringResource(R.string.nova_launcher_export_another),
                    caption = stringResource(R.string.nova_launcher_export_start_hint),
                    trailing = NovaRowTrailing.Opens,
                    onClick = { push(actions.launcherPage) },
                )
            }
        }
        is NovaLauncherExportUiState.Stopped -> {
            item(key = "launchers-summary", contentType = "status") {
                NovaPanelStatusText(caption = stringResource(stopMessage(state.reason)), announce = true)
            }
            val folderTarget = state.target?.takeIf {
                state.reason !in setOf(
                    NovaLauncherExportStop.NO_PICKER,
                    NovaLauncherExportStop.NO_GAMES,
                    NovaLauncherExportStop.HOST_UNKNOWN,
                    NovaLauncherExportStop.PICK_LOST,
                )
            }
            if (folderTarget != null) item(key = "launchers-pick", contentType = "row") { PickFolderRow(actions, folderTarget) }
            item(key = "launchers-start", contentType = "row") {
                NovaRow(
                    title = stringResource(R.string.nova_launcher_export_start),
                    caption = stringResource(R.string.nova_launcher_export_start_hint),
                    trailing = NovaRowTrailing.Opens,
                    onClick = { push(actions.launcherPage) },
                )
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun PickFolderRow(actions: NovaLauncherExportActions, target: NovaLauncherTarget) {
    NovaRow(
        title = stringResource(R.string.nova_launcher_export_pick),
        caption = stringResource(R.string.nova_launcher_export_pick_hint),
        onClick = { actions.onPickFolder(target) },
    )
}

private fun stopMessage(reason: NovaLauncherExportStop): Int = when (reason) {
    NovaLauncherExportStop.ACCESS_LOST -> R.string.nova_launcher_export_stop_access
    NovaLauncherExportStop.MISSING -> R.string.nova_launcher_export_stop_missing
    NovaLauncherExportStop.READ_ONLY -> R.string.nova_launcher_export_stop_read_only
    NovaLauncherExportStop.NAME_IN_USE -> R.string.nova_launcher_export_stop_name_in_use
    NovaLauncherExportStop.PROVIDER -> R.string.nova_launcher_export_stop_provider
    NovaLauncherExportStop.NO_PICKER -> R.string.nova_launcher_export_stop_no_picker
    NovaLauncherExportStop.NO_GAMES -> R.string.nova_launcher_export_stop_no_games
    NovaLauncherExportStop.HOST_UNKNOWN -> R.string.nova_launcher_export_stop_host
    NovaLauncherExportStop.PICK_LOST -> R.string.nova_launcher_export_stop_pick_lost
}

/**
 * The library's side of the export: the launcher Choice page, the system folder picker, ES-DE's
 * second folder, and the setup steps. Built in the library's onCreate, before it starts, so the
 * picker can be registered; the export itself lives in [NovaLauncherExportViewModel].
 */
internal class NovaLauncherExportController(
    private val activity: ComponentActivity,
    factory: NovaLauncherExportViewModel.Factory,
    private val games: () -> List<PolarisGame>,
) {
    private val viewModel = ViewModelProvider(activity, factory)[NovaLauncherExportViewModel::class.java]
    private val picker = activity.registerForActivityResult(ActivityResultContracts.OpenDocumentTree(), ::onPicked)

    val state: StateFlow<NovaLauncherExportUiState> = viewModel.state

    val actions = NovaLauncherExportActions(
        launcherPage = ::launcherPage,
        setupPage = ::setupPage,
        onUpdate = { viewModel.update(games()) },
        onPickFolder = { target -> pick(target, NovaLauncherFolderRole.ENTRIES) },
        onCancel = viewModel::cancel,
    )

    private fun launcherPage(): NovaPage = NovaCommonPage.Choice(
        key = "launcher-export-targets",
        title = activity.getString(R.string.nova_launcher_export_choose_title),
        options = NovaLauncherTarget.entries.map { NovaOption(it, it.label, caption = activity.getString(hintFor(it))) },
        current = null,
        initialFocus = viewModel.lastTarget ?: NovaLauncherTarget.entries.first(),
        onChoose = { target -> pick(target, NovaLauncherFolderRole.ENTRIES) },
    )

    private fun hintFor(target: NovaLauncherTarget): Int = when (target) {
        NovaLauncherTarget.BEACON -> R.string.nova_launcher_export_beacon_hint
        NovaLauncherTarget.ES_DE -> R.string.nova_launcher_export_esde_hint
        NovaLauncherTarget.DAIJISHO -> R.string.nova_launcher_export_daijisho_hint
        NovaLauncherTarget.PEGASUS -> R.string.nova_launcher_export_pegasus_hint
    }

    private fun pick(target: NovaLauncherTarget, role: NovaLauncherFolderRole) {
        if (viewModel.running) return
        viewModel.beginPick(target, role)
        // The picker opens where this launcher's folder was last time.
        val initial = viewModel.folder(target, role)?.let { tree ->
            runCatching { DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)) }.getOrNull()
        }
        try {
            picker.launch(initial)
        } catch (e: ActivityNotFoundException) {
            viewModel.abandonPick()
            viewModel.stop(target, NovaLauncherExportStop.NO_PICKER)
        }
    }

    private fun onPicked(uri: Uri?) {
        val (target, role) = viewModel.takePick() ?: run {
            // A folder with no launcher to match, which a restored screen can still be handed: say
            // so, rather than nothing. Its access is not kept and nothing is written.
            if (uri != null) viewModel.stop(null, NovaLauncherExportStop.PICK_LOST)
            return
        }
        if (uri == null) {
            // Leaving ES-DE's own picker still adds the games; leaving the first adds nothing.
            if (role == NovaLauncherFolderRole.ES_DE) viewModel.start(target, games(), esDe = null)
            return
        }
        if (!viewModel.rememberFolder(target, role, uri)) {
            viewModel.stop(target, NovaLauncherExportStop.ACCESS_LOST)
            return
        }
        when {
            role == NovaLauncherFolderRole.ES_DE -> viewModel.start(target, games(), esDe = uri)
            target.usesConfigFolder -> askForEsDeFolder(target)
            else -> viewModel.start(target, games(), esDe = null)
        }
    }

    private enum class EsDeChoice { PICK, SAVED, SKIP }

    private fun askForEsDeFolder(target: NovaLauncherTarget) {
        val saved = viewModel.folder(target, NovaLauncherFolderRole.ES_DE)
        val panel = activity.novaSurfaces.panel
        if (!panel.isOpen) {
            viewModel.start(target, games(), esDe = saved)
            return
        }
        val options = listOfNotNull(
            saved?.let {
                NovaOption(
                    EsDeChoice.SAVED,
                    activity.getString(R.string.nova_launcher_export_esde_saved),
                    caption = activity.getString(R.string.nova_launcher_export_esde_saved_hint),
                )
            },
            NovaOption(
                EsDeChoice.PICK,
                activity.getString(R.string.nova_launcher_export_esde_pick),
                caption = activity.getString(R.string.nova_launcher_export_esde_pick_hint),
            ),
            NovaOption(
                EsDeChoice.SKIP,
                activity.getString(R.string.nova_launcher_export_esde_skip),
                caption = activity.getString(R.string.nova_launcher_export_esde_skip_hint),
            ),
        )
        panel.push(
            NovaCommonPage.Choice(
                key = "launcher-export-esde",
                title = activity.getString(R.string.nova_launcher_export_esde_title),
                options = options,
                current = null,
                initialFocus = options.first().value,
                onChoose = { choice ->
                    when (choice) {
                        EsDeChoice.SAVED -> viewModel.start(target, games(), esDe = saved)
                        EsDeChoice.PICK -> pick(target, NovaLauncherFolderRole.ES_DE)
                        EsDeChoice.SKIP -> viewModel.start(target, games(), esDe = null)
                    }
                },
            ),
        )
    }

    private fun setupPage(): NovaPage {
        val finished = state.value as? NovaLauncherExportUiState.Finished
        val target = finished?.report?.target ?: viewModel.lastTarget ?: NovaLauncherTarget.BEACON
        val folder = finished?.folderLabel ?: NovaLauncherTarget.FOLDER_NAME
        val command = target.launchCommand(activity.packageName)
        val steps = when (target) {
            NovaLauncherTarget.BEACON -> activity.getString(R.string.nova_launcher_export_setup_beacon, folder, command)
            NovaLauncherTarget.DAIJISHO -> activity.getString(R.string.nova_launcher_export_setup_daijisho, folder, command)
            NovaLauncherTarget.PEGASUS -> activity.getString(R.string.nova_launcher_export_setup_pegasus, folder)
            NovaLauncherTarget.ES_DE -> activity.getString(
                if (finished?.esDeLinked == true) R.string.nova_launcher_export_setup_esde else R.string.nova_launcher_export_setup_esde_unlinked,
                folder,
            )
        }
        return NovaCommonPage.Notice(
            key = "launcher-export-setup",
            title = activity.getString(R.string.nova_launcher_export_setup_title, target.label),
            message = steps + "\n\n" + activity.getString(R.string.nova_launcher_export_setup_footer),
            primary = command?.let {
                NovaAction(activity.getString(R.string.nova_launcher_export_copy)) { copy(it) }
            },
            closeLabel = activity.getString(R.string.nova_launcher_export_close),
        )
    }

    private fun copy(command: String) {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(activity.getString(R.string.nova_launcher_export_copy), command))
    }
}
