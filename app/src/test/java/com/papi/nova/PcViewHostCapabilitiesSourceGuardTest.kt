package com.papi.nova

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The host menu's Host features row (#348) is wired where PcView opens and forgets hosts: what a
 * paired host reports is recorded as polls arrive, the menu reads this poll's reply or the
 * recorded one, deleting a host forgets it, and no launch path reads the record.
 */
class PcViewHostCapabilitiesSourceGuardTest {

    @Test
    fun pcViewRecordsReadsAndForgetsHostCapabilities() {
        val pcView = readSource("src/main/java/com/papi/nova/PcView.kt")

        val observe = pcView.section("viewModel.computersLiveData.observe(this)", "initializeViews(prefs)")
        assertTrue(
            "every poll's reply is recorded, including while the menu holds updates",
            observe.indexOf("hostCapabilityCache.record(it.details)") in 0 until observe.indexOf("if (!freezeUpdates)"),
        )

        val hostPanel = pcView.section("private fun showHostPanel(", "private fun leaveHostPanel()")
        assertTrue(
            "the host menu explains what the host last reported, live or recorded",
            hostPanel.contains("capabilities = hostCapabilityCache.snapshotFor(details)"),
        )

        val removal = pcView.section("private fun removeComputer(", "removalViewModel?.removeComputer(details.uuid)")
        assertTrue("deleting a host forgets its record", removal.contains("NovaHostCapabilityCache(appContext).forget(details.uuid)"))
    }

    @Test
    fun noLaunchOrInputPathReadsTheRecord() {
        // The record describes; operations keep asking the host. These files decide launches.
        for (path in listOf(
            "src/main/java/com/papi/nova/Game.kt",
            "src/main/java/com/papi/nova/nvstream/NvConnection.kt",
            "src/main/java/com/papi/nova/utils/ServerHelper.kt",
            "src/main/java/com/papi/nova/ShortcutTrampoline.kt",
            "src/main/java/com/papi/nova/ui/NovaLibraryActivity.kt",
        )) {
            val source = readSource(path)
            assertFalse("$path reads the capability record", source.contains("NovaHostCapabilityCache"))
            if (!path.endsWith("NvConnection.kt")) {
                assertFalse("$path reads host evidence", source.contains("hostEvidence"))
            }
        }
    }

    @Test
    fun permissionCopyUsesThisAttemptOnlyAfterAHostRefusal() {
        val connection = readSource("src/main/java/com/papi/nova/nvstream/NvConnection.kt")
        assertTrue(connection.section("private fun startApp()", "val streamConfig =").contains("permissionAttempt = null"))
        assertTrue(connection.contains("currentHostEvidence = details.hostEvidence"))
        assertTrue(connection.contains("it to NovaHostFeature.WATCH"))
        assertTrue(connection.contains("it to NovaHostFeature.LAUNCH"))
        val game = readSource("src/main/java/com/papi/nova/Game.kt")
        assertTrue(game.section("403 -> {", "-408 -> {").contains("conn?.permissionAttempt"))
    }

    private fun readSource(path: String): String =
        String(Files.readAllBytes(Path.of(path)), StandardCharsets.UTF_8)

    private fun String.section(startMarker: String, endMarker: String): String {
        val startIndex = indexOf(startMarker)
        val endIndex = indexOf(endMarker, startIndex + startMarker.length)
        assertTrue("Missing source marker: $startMarker", startIndex >= 0)
        assertTrue("Missing source marker after $startMarker: $endMarker", endIndex > startIndex)
        return substring(startIndex, endIndex)
    }
}
