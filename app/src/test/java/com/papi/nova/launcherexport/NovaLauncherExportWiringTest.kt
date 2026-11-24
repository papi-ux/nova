package com.papi.nova.launcherexport

import android.app.Activity
import com.papi.nova.AppView
import com.papi.nova.Game
import com.papi.nova.ShortcutTrampoline
import com.papi.nova.manager.WorkerLaunchContract
import com.papi.nova.nvstream.http.ComputerDetails
import com.papi.nova.nvstream.http.NvApp
import com.papi.nova.shared.polaris.model.PolarisGame
import com.papi.nova.utils.ShortcutHelper
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Where the export meets the rest of Nova: the extras and component the launchers name, the keys
 * the single-game export shares, which library games are exported, and that Library Options shows
 * it with no storage permission added.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NovaLauncherExportWiringTest {
    private val host = "11111111-2222-3333-4444-555555555555"
    private val app = "aaaaaaaa-0000-0000-0000-000000000001"

    @After
    fun clear() {
        ShortcutHelper.artFileContentToExport = null
    }

    @Test
    fun pegasusLaunchesTheTrampolineWithTheExtrasItReads() {
        assertEquals(ShortcutTrampoline::class.java.name, NovaLauncherTarget.TRAMPOLINE_ACTIVITY)
        val launch = NovaLauncherPegasus.gameBlock(
            NovaLauncherPegasus.Game(host, app, 7, "Portal", "Portal.art", null),
            "com.papi.nova",
        ).single { it.startsWith("launch:") }
        assertTrue(launch.contains("-e ${AppView.UUID_EXTRA} $host"))
        assertTrue(launch.contains("-e ${Game.EXTRA_APP_UUID} $app"))
        assertTrue(launch.contains("-e ${Game.EXTRA_APP_ID} 7"))
    }

    @Test
    fun theSingleGameExportAndTheTrampolineShareTheEntryKeys() {
        assertEquals(NovaLauncherEntry.KEY_HOST_UUID, ShortcutHelper.KEY_HOST_UUID)
        assertEquals(NovaLauncherEntry.KEY_HOST_NAME, ShortcutHelper.KEY_HOST_NAME)
        assertEquals(NovaLauncherEntry.KEY_APP_UUID, ShortcutHelper.KEY_APP_UUID)
        assertEquals(NovaLauncherEntry.KEY_APP_NAME, ShortcutHelper.KEY_APP_NAME)
        assertEquals(NovaLauncherEntry.KEY_APP_ID, ShortcutHelper.KEY_APP_ID)
    }

    @Test
    fun theSingleGameExportKeepsAHostileNameOnItsOwnLine() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val computer = ComputerDetails().apply {
            uuid = host
            name = "PC\n[host_uuid] 99999999-9999-9999-9999-999999999999"
        }
        ShortcutHelper(activity).exportLauncherFile(computer, NvApp("Portal\n[app_id] 1", app, 7, false))
        val entry = NovaLauncherEntry.parse(ShortcutHelper.artFileContentToExport!!) as NovaLauncherEntry.Parsed.Entry
        assertEquals(host, entry.values[NovaLauncherEntry.KEY_HOST_UUID])
        assertEquals("7", entry.values[NovaLauncherEntry.KEY_APP_ID])
        assertEquals(NovaLauncherEntry.Identity(host, app, 7), entry.identity)
    }

    @Test
    fun spacesAndGamesWithoutAStableIdentityAreLeftOut() {
        val games = listOf(
            PolarisGame(id = app, appId = 7, name = "Portal"),
            PolarisGame(id = WorkerLaunchContract.APP_UUID, appId = WorkerLaunchContract.APP_ID, name = "Space"),
            PolarisGame(id = "space.alex.library-v1", appId = 0, name = "Alex's library"),
            PolarisGame(id = "g", appId = 3, name = "No UUID"),
        )
        val selection = NovaLauncherExportViewModel.exportable(games)
        assertEquals(listOf(NovaLauncherGame(app, 7, "Portal")), selection.games)
        assertEquals(3, selection.skipped)
    }

    @Test
    fun aRepeatedAppIsOneGameAndNotOneLeftOut() {
        // Progress counts what the exporter works through; a repeat is neither a second game nor skipped (#349 P10).
        val games = listOf(
            PolarisGame(id = app, appId = 7, name = "Portal"),
            PolarisGame(id = app.uppercase(), appId = 7, name = "Portal again"),
            PolarisGame(id = "g", appId = 3, name = "No UUID"),
        )
        val selection = NovaLauncherExportViewModel.exportable(games)
        assertEquals(listOf(NovaLauncherGame(app, 7, "Portal")), selection.games)
        assertEquals(1, selection.skipped)
    }

    @Test
    fun theOpenPickersLauncherIsSavedAndAFolderWithNoneIsReported() {
        // #349 P2: the pending launcher lives in the screen's SavedStateHandle, never only in memory.
        val viewModel = File("src/main/java/com/papi/nova/launcherexport/NovaLauncherExportViewModel.kt").readText()
        val panel = File("src/main/java/com/papi/nova/ui/NovaLauncherExportPanel.kt").readText()
        assertTrue(viewModel.contains("extras.createSavedStateHandle()"))
        assertFalse(viewModel.contains("var pendingPick"))
        val onPicked = panel.substring(panel.indexOf("private fun onPicked("), panel.indexOf("private enum class EsDeChoice"))
        assertTrue(onPicked.contains("viewModel.takePick()"))
        assertTrue(onPicked.contains("NovaLauncherExportStop.PICK_LOST"))
        assertTrue(panel.contains("onPickFolder = { target -> pick(target, NovaLauncherFolderRole.ENTRIES) }"))
    }

    @Test
    fun libraryOptionsShowsTheLaunchersRowsWithTheLiveLibrary() {
        val activity = File("src/main/java/com/papi/nova/ui/NovaLibraryActivity.kt").readText()
        val panels = File("src/main/java/com/papi/nova/ui/NovaLibraryPanels.kt").readText()
        assertTrue(activity.contains("games = { allGames }"))
        assertTrue(activity.contains("hostUuid = streamPcUuid"))
        assertTrue(activity.contains("launchers = launcherExportState"))
        assertTrue(activity.contains("launchers = launcherExport.actions"))
        assertTrue(
            "Launchers sits after Artwork",
            panels.indexOf("novaLauncherExportRows(ui.launchers") > panels.indexOf("artworkRows(ui.artwork, actions)"),
        )
    }

    @Test
    fun noStoragePermissionIsAsked() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        for (permission in listOf("READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "MANAGE_EXTERNAL_STORAGE", "READ_MEDIA_")) {
            assertFalse(permission, manifest.contains(permission))
        }
    }
}
