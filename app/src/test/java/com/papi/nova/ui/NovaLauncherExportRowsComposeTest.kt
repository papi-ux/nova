package com.papi.nova.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.papi.nova.R
import com.papi.nova.launcherexport.NovaLauncherConfigResult
import com.papi.nova.launcherexport.NovaLauncherExportFailure
import com.papi.nova.launcherexport.NovaLauncherExportProblem
import com.papi.nova.launcherexport.NovaLauncherExportReport
import com.papi.nova.launcherexport.NovaLauncherExportStop
import com.papi.nova.launcherexport.NovaLauncherExportUiState
import com.papi.nova.launcherexport.NovaLauncherTarget
import com.papi.nova.ui.panel.NovaPage
import com.papi.nova.ui.panel.setPanelContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Library Options' Launchers rows through the export's lifecycle, in the shared contract's words:
 * start, progress with Cancel, the summary with Setup steps and Update games, and a folder problem
 * with Pick folder.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NovaLauncherExportRowsComposeTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var state by mutableStateOf<NovaLauncherExportUiState>(NovaLauncherExportUiState.Idle)
    private val calls = mutableListOf<String>()
    private val actions = NovaLauncherExportActions(
        launcherPage = { calls += "launchers"; ExportTestPage("launchers") },
        setupPage = { calls += "setup"; ExportTestPage("setup") },
        onUpdate = { calls += "update" },
        onPickFolder = { target -> calls += "pick ${target.id}" },
        onCancel = { calls += "cancel" },
    )

    private fun host() = rule.setPanelContent {
        LazyColumn { novaLauncherExportRows(state, actions) { build -> build() } }
    }

    private fun string(id: Int, vararg args: Any): String = rule.activity.getString(id, *args)

    private fun report(
        target: NovaLauncherTarget = NovaLauncherTarget.PEGASUS,
        failures: List<String> = emptyList(),
        cancelled: Boolean = false,
        problem: NovaLauncherExportProblem? = null,
    ) = NovaLauncherExportReport(
        target = target,
        total = 10,
        processed = 6,
        added = 3,
        updated = 1,
        unchanged = 2,
        renamed = 1,
        failures = failures.map { NovaLauncherExportFailure(it, NovaLauncherExportProblem.PROVIDER) },
        coversWritten = 2,
        coversKept = 1,
        coversUnavailable = 0,
        coverFailures = 0,
        config = NovaLauncherConfigResult.Written,
        cancelled = cancelled,
        problem = problem,
    )

    @Test
    fun theStartRowNamesTheFourLaunchersAndOpensTheirChoice() {
        host()
        rule.onNodeWithText(string(R.string.nova_launcher_export_start_hint)).assertExists()
        rule.onNodeWithText(string(R.string.nova_launcher_export_start)).performClick()
        assertEquals(listOf("launchers"), calls)
    }

    @Test
    fun progressNamesThePcAndCancelStopsAfterTheGameInHand() {
        state = NovaLauncherExportUiState.Running(NovaLauncherTarget.ES_DE, completed = 2, total = 10, hostName = "Gaming PC")
        host()
        rule.onNodeWithText(string(R.string.nova_launcher_export_running, 3, 10, "Gaming PC")).assertExists()
        rule.onNodeWithText(string(R.string.nova_launcher_export_cancel)).performClick()
        assertEquals(listOf("cancel"), calls)

        state = (state as NovaLauncherExportUiState.Running).copy(cancelling = true)
        rule.onNodeWithText(string(R.string.nova_launcher_export_cancelling)).assertExists()
        rule.onNodeWithText(string(R.string.nova_launcher_export_cancel)).assertDoesNotExist()
    }

    @Test
    fun theSummaryCountsNamesTheFirstFailuresAndOffersSetupAndUpdate() {
        state = NovaLauncherExportUiState.Finished(
            report(failures = listOf("Portal", "Celeste", "Hades", "Doom")),
            folderLabel = "ROMs/nova",
            skipped = 2,
            esDeLinked = false,
        )
        host()
        rule.onNodeWithText(string(R.string.nova_launcher_export_summary, 3, 1, 2, 4), substring = true).assertExists()
        val names = string(R.string.nova_launcher_export_failed_more, "Portal, Celeste, Hades", 1)
        rule.onNodeWithText(string(R.string.nova_launcher_export_failed_names, names), substring = true).assertExists()
        rule.onNodeWithText(string(R.string.nova_launcher_export_covers, 2, 1), substring = true).assertExists()
        rule.onNodeWithText(string(R.string.nova_launcher_export_skipped, 2), substring = true).assertExists()

        rule.onNodeWithText(string(R.string.nova_launcher_export_setup)).performClick()
        rule.onNodeWithText(string(R.string.nova_launcher_export_update)).performClick()
        assertEquals(listOf("setup", "update"), calls)
    }

    @Test
    fun aCancelledRunSaysWhatStays() {
        state = NovaLauncherExportUiState.Finished(report(cancelled = true), "ROMs/nova", skipped = 0, esDeLinked = false)
        host()
        rule.onNodeWithText(string(R.string.nova_launcher_export_cancelled, 6), substring = true).assertExists()
    }

    @Test
    fun anEsDeRunWithoutItsFolderSaysTheSystemWasNotMerged() {
        state = NovaLauncherExportUiState.Finished(report(NovaLauncherTarget.ES_DE).copy(config = null), "ROMs/nova", 0, esDeLinked = false)
        host()
        rule.onNodeWithText(string(R.string.nova_launcher_export_esde_unlinked), substring = true).assertExists()
    }

    @Test
    fun aFolderProblemIsOneSentenceAndPickFolder() {
        state = NovaLauncherExportUiState.Stopped(NovaLauncherTarget.BEACON, NovaLauncherExportStop.ACCESS_LOST)
        host()
        rule.onNodeWithText(string(R.string.nova_launcher_export_stop_access)).assertExists()
        rule.onNodeWithText(string(R.string.nova_launcher_export_pick)).performClick()
        assertEquals(listOf("pick beacon"), calls)
    }

    @Test
    fun pickFolderIsForTheLauncherTheRowsAreAbout() {
        // Before any run finished, the last launcher is not this one, or there is none (#349 P1).
        state = NovaLauncherExportUiState.Stopped(NovaLauncherTarget.ES_DE, NovaLauncherExportStop.ACCESS_LOST)
        host()
        rule.onNodeWithText(string(R.string.nova_launcher_export_pick)).performClick()
        state = NovaLauncherExportUiState.Finished(report(problem = NovaLauncherExportProblem.MISSING), "ROMs/nova", 0, false)
        rule.onNodeWithText(string(R.string.nova_launcher_export_pick)).performClick()
        assertEquals(listOf("pick esde", "pick pegasus"), calls)
    }

    @Test
    fun aFolderWithNoLauncherToMatchIsReportedAndNotOfferedAgain() {
        state = NovaLauncherExportUiState.Stopped(null, NovaLauncherExportStop.PICK_LOST)
        host()
        rule.onNodeWithText(string(R.string.nova_launcher_export_stop_pick_lost)).assertExists()
        rule.onNodeWithText(string(R.string.nova_launcher_export_pick)).assertDoesNotExist()
        rule.onNodeWithText(string(R.string.nova_launcher_export_start)).performClick()
        assertEquals(listOf("launchers"), calls)
    }

    @Test
    fun aRunThatLostItsFolderPartWayOffersPickFolderInsteadOfUpdate() {
        state = NovaLauncherExportUiState.Finished(report(problem = NovaLauncherExportProblem.MISSING), "ROMs/nova", 0, false)
        host()
        rule.onNodeWithText(string(R.string.nova_launcher_export_stop_missing), substring = true).assertExists()
        rule.onNodeWithText(string(R.string.nova_launcher_export_pick)).assertExists()
        rule.onNodeWithText(string(R.string.nova_launcher_export_update)).assertDoesNotExist()
    }

    @Test
    fun withoutAFolderPickerThereIsNoFolderToPick() {
        state = NovaLauncherExportUiState.Stopped(NovaLauncherTarget.BEACON, NovaLauncherExportStop.NO_PICKER)
        host()
        rule.onNodeWithText(string(R.string.nova_launcher_export_stop_no_picker)).assertExists()
        rule.onNodeWithText(string(R.string.nova_launcher_export_pick)).assertDoesNotExist()
    }
}

private class ExportTestPage(override val key: String) : NovaPage {
    override val title: String get() = key
}
