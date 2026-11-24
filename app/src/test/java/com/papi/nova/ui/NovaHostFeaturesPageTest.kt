package com.papi.nova.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.papi.nova.R
import com.papi.nova.hosts.NovaHostCapabilitySnapshot
import com.papi.nova.hosts.NovaHostEvidence
import com.papi.nova.hosts.NovaHostFeature
import com.papi.nova.nvstream.http.ComputerDetails
import com.papi.nova.nvstream.http.PairingManager
import com.papi.nova.ui.panel.NovaCommonPage
import com.papi.nova.ui.panel.NovaMenuItem
import com.papi.nova.ui.panel.NovaPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.cert.X509Certificate

/**
 * The Host features row and page as a player reads them (#348): what is withheld and why, pairing,
 * a reply recorded while the PC was online, and a PC Nova has not reached.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NovaHostFeaturesPageTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val now = 1_800_000_000_000L
    private val list = 1L shl 24
    private val view = 1L shl 25
    private val launch = 1L shl 26

    private fun snapshot(
        permission: Long? = launch or view or list,
        paired: Boolean = true,
        fresh: Boolean = true,
        observedAt: Long = now,
        vdCapable: Boolean? = null,
        vdReady: Boolean? = null,
        commands: Int = 0,
    ) = NovaHostCapabilitySnapshot(NovaHostEvidence(paired, permission, vdCapable, vdReady, commands), fresh, observedAt)

    private fun page(snapshot: NovaHostCapabilitySnapshot?): NovaPage = novaHostFeaturesPage(context, "gaming-pc", snapshot, now)

    private fun NovaPage.rows(): List<NovaMenuItem.Opens> = (this as NovaCommonPage.Menu).items.map { it as NovaMenuItem.Opens }

    private fun NovaPage.row(key: String) = rows().first { it.key == key }

    private fun NovaMenuItem.Opens.message() = (page() as NovaCommonPage.Notice).message

    @Test
    fun refusalCopyDistinguishesLaunchFromWatchAndLeavesUnknownRepliesAlone() {
        val evidence = snapshot(permission = view or list).evidence
        assertEquals(
            context.getString(R.string.nova_host_reason_needs_permission, context.getString(NovaHostFeature.LAUNCH.verbRes)),
            novaHostPermissionRefusalMessage(context, evidence to NovaHostFeature.LAUNCH),
        )
        assertNull(novaHostPermissionRefusalMessage(context, evidence to NovaHostFeature.WATCH))
        assertNull(novaHostPermissionRefusalMessage(context, snapshot(permission = null).evidence to NovaHostFeature.LAUNCH))
        assertNull(novaHostPermissionRefusalMessage(context, snapshot(paired = false).evidence to NovaHostFeature.LAUNCH))
        assertNull(novaHostPermissionRefusalMessage(context, null))
        val withheldWatch = novaHostPermissionRefusalMessage(context, snapshot(permission = list).evidence to NovaHostFeature.WATCH)
        assertEquals(context.getString(R.string.nova_host_reason_needs_permission, context.getString(NovaHostFeature.WATCH.verbRes)), withheldWatch)
    }

    @Test
    fun aDeviceThatCannotLaunchIsToldWhyAndWhere() {
        val withheld = snapshot(permission = view or list)

        val row = novaHostFeaturesRow(context, withheld, now)
        assertEquals(context.getString(R.string.nova_host_features_value_needs_permission), row.value)
        assertEquals(
            context.getString(R.string.nova_host_features_caption_needs_permission, context.getString(R.string.nova_host_feature_launch_verb)),
            row.caption,
        )
        assertEquals(R.drawable.ic_warning, row.iconRes)

        val launchRow = page(withheld).row("launch")
        assertEquals(context.getString(R.string.nova_host_state_needs_permission), launchRow.value)
        assertTrue(launchRow.message().contains("web UI"))
        assertEquals(context.getString(R.string.nova_host_state_allowed), page(withheld).row("watch").value)
    }

    @Test
    fun thePageListsEveryGroupInOrderUnderTheHostsName() {
        val shown = page(snapshot(vdCapable = true, vdReady = false, commands = 2, permission = launch or (1L shl 20)))
        assertEquals(
            listOf("launch", "watch", "list", "input", "clipboard", "commands", "virtual_display"),
            shown.rows().map { it.key },
        )
        assertEquals("gaming-pc", (shown as NovaCommonPage.Menu).header!!.title)
        assertEquals(context.getString(R.string.nova_host_state_host_setup), shown.row("virtual_display").value)
        assertEquals(context.getString(R.string.nova_host_state_available), shown.row("commands").value)
        assertEquals(context.getString(R.string.nova_host_reason_commands_ready, 2), shown.row("commands").message())
    }

    @Test
    fun groupedInputsSayWhichOnesAreMissing() {
        val some = snapshot(permission = launch or (1L shl 8))
        val input = page(some).row("input")
        assertEquals(context.getString(R.string.nova_host_state_mixed), input.value)
        val message = input.message()
        assertTrue(message, message.contains(context.getString(R.string.nova_host_feature_controller) + ": " + context.getString(R.string.nova_host_state_allowed)))
        assertTrue(message, message.contains(context.getString(R.string.nova_host_feature_mouse) + ": " + context.getString(R.string.nova_host_state_needs_permission)))
        assertTrue(message.contains(context.getString(R.string.nova_host_reason_group_needs_permission)))
    }

    @Test
    fun aHostThatReportsNoPermissionsSaysSoAndKeepsUsualBehaviour() {
        val stock = snapshot(permission = null)
        val row = novaHostFeaturesRow(context, stock, now)
        assertNull("nothing withheld, nothing to flag", row.value)
        assertEquals(context.getString(R.string.nova_host_features_caption), row.caption)
        val launchRow = page(stock).row("launch")
        assertEquals(context.getString(R.string.nova_host_state_not_reported), launchRow.value)
        assertEquals(context.getString(R.string.nova_host_reason_not_reported), launchRow.message())
        assertEquals(context.getString(R.string.nova_host_reason_not_reported), page(stock).row("input").message())
    }

    @Test
    fun anUnpairedHostAsksForPairingFirst() {
        val unpaired = snapshot(permission = 0L, paired = false)
        val row = novaHostFeaturesRow(context, unpaired, now)
        assertEquals(context.getString(R.string.nova_host_features_value_pair), row.value)
        assertEquals(context.getString(R.string.nova_host_state_pair_first), page(unpaired).row("launch").value)
    }

    @Test
    fun aRecordedReplySaysWhenItWasReportedOnEveryExplanation() {
        val recorded = snapshot(fresh = false, observedAt = now - 5 * 60_000)
        val row = novaHostFeaturesRow(context, recorded, now)
        assertEquals(context.getString(R.string.nova_host_features_value_stale), row.value)
        assertTrue(row.caption, row.caption.contains("5 minutes ago"))
        val shown = page(recorded) as NovaCommonPage.Menu
        assertTrue(shown.header!!.status!!.contains("5 minutes ago"))
        assertTrue(shown.row("launch").message().contains("checked again when the PC is online"))
    }

    @Test
    fun aWithheldPermissionOutranksTheRecordedLabel() {
        val recordedWithheld = snapshot(permission = view, fresh = false, observedAt = now - 60_000)
        assertEquals(
            context.getString(R.string.nova_host_features_value_needs_permission),
            novaHostFeaturesRow(context, recordedWithheld, now).value,
        )
    }

    @Test
    fun aHostNovaHasNotReachedSaysSo() {
        assertEquals(context.getString(R.string.nova_host_features_caption_unchecked), novaHostFeaturesRow(context, null, now).caption)
        val notice = page(null) as NovaCommonPage.Notice
        assertEquals(context.getString(R.string.nova_host_features_unchecked_message), notice.message)
    }

    @Test
    fun theHostMenuOffersTheRowAndReadsThisPollsReplyByDefault() {
        val details = ComputerDetails().apply {
            name = "gaming-pc"
            uuid = "host-1"
            state = ComputerDetails.State.ONLINE
            pairState = PairingManager.PairState.PAIRED
            serverCert = mock(X509Certificate::class.java)
            hostEvidence = NovaHostEvidence(true, view or list, null, null, 0)
        }
        val items = novaHostMenuItems(context, details, needsPairing = false, sleepOffered = false, actions = NoopHostActions)
        val row = items.first { it.key == NOVA_HOST_FEATURES_KEY } as NovaMenuItem.Opens
        assertEquals(context.getString(R.string.nova_host_features_row), row.label)
        assertEquals(context.getString(R.string.nova_host_features_value_needs_permission), row.value)
        val opened = row.page() as NovaCommonPage.Menu
        assertEquals(context.getString(R.string.nova_host_state_needs_permission), opened.items.map { it as NovaMenuItem.Opens }.first { it.key == "launch" }.value)

        // An offline host has no poll's reply; the screen passes the recorded one, or nothing.
        details.state = ComputerDetails.State.OFFLINE
        val offline = novaHostMenuItems(context, details, needsPairing = false, sleepOffered = false, actions = NoopHostActions)
            .first { it.key == NOVA_HOST_FEATURES_KEY } as NovaMenuItem.Opens
        assertEquals(context.getString(R.string.nova_host_features_caption_unchecked), offline.caption)
    }

    private object NoopHostActions : NovaHostMenuActions {
        private val notice = NovaCommonPage.Notice(key = "n", title = "", message = "", closeLabel = "")
        override fun wake() = Unit
        override fun sendWakeOnLan() = Unit
        override fun pair() = Unit
        override fun otpPairPage(): NovaPage = notice
        override fun scanQr() = Unit
        override fun hostConsolePage(): NovaPage = notice
        override fun openLibrary() = Unit
        override fun checkLibrary() = Unit
        override fun watch() = Unit
        override fun resume() = Unit
        override fun endSession() = Unit
        override fun sleep() = Unit
        override fun appList() = Unit
        override fun testNetwork() = Unit
        override fun editWakeAddress() = Unit
        override fun delete() = Unit
    }
}
