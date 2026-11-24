package com.papi.nova.hosts

import com.papi.nova.hosts.NovaHostFeature.CLIPBOARD_RECEIVE
import com.papi.nova.hosts.NovaHostFeature.CLIPBOARD_SEND
import com.papi.nova.hosts.NovaHostFeature.CONTROLLER_INPUT
import com.papi.nova.hosts.NovaHostFeature.HOST_COMMANDS
import com.papi.nova.hosts.NovaHostFeature.KEYBOARD_INPUT
import com.papi.nova.hosts.NovaHostFeature.LAUNCH
import com.papi.nova.hosts.NovaHostFeature.LIST_APPS
import com.papi.nova.hosts.NovaHostFeature.VIRTUAL_DISPLAY
import com.papi.nova.hosts.NovaHostFeature.WATCH
import com.papi.nova.hosts.NovaHostFeatureState.HOST_SETUP
import com.papi.nova.hosts.NovaHostFeatureState.NEEDS_PERMISSION
import com.papi.nova.hosts.NovaHostFeatureState.NONE_SET_UP
import com.papi.nova.hosts.NovaHostFeatureState.NOT_OFFERED
import com.papi.nova.hosts.NovaHostFeatureState.NOT_REPORTED
import com.papi.nova.hosts.NovaHostFeatureState.PAIR_FIRST
import com.papi.nova.hosts.NovaHostFeatureState.SUPPORTED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a host's reply leaves each feature as (#348), from the fields it actually sent. The bits
 * are Apollo's PERM enum as ComputerDetails quotes it; nothing depends on the host's name.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NovaHostCapabilitiesTest {
    private val list = 1L shl 24
    private val view = 1L shl 25
    private val launch = 1L shl 26
    private val controller = 1L shl 8
    private val keyboard = 1L shl 12
    private val clipboardSet = 1L shl 16
    private val serverCommand = 1L shl 20

    private fun evidence(
        permission: Long? = null,
        paired: Boolean = true,
        vdCapable: Boolean? = null,
        vdReady: Boolean? = null,
        commands: Int = 0,
    ) = NovaHostEvidence(paired, permission, vdCapable, vdReady, commands)

    @Test
    fun apolloDefaultForALaterDeviceListsAndWatchesButCannotLaunch() {
        // Apollo gives full permissions only to the first device it pairs; later ones get view | list.
        val second = evidence(permission = view or list)
        assertEquals(SUPPORTED, second.state(LIST_APPS))
        assertEquals(SUPPORTED, second.state(WATCH))
        assertEquals(NEEDS_PERMISSION, second.state(LAUNCH))
        assertEquals(NEEDS_PERMISSION, second.state(CONTROLLER_INPUT))
    }

    @Test
    fun launchGrantsWatchingButListingGrantsNeither() {
        // The old debug dump read List as granting View and Launch; the enum says _allow_view = view | launch.
        val listOnly = evidence(permission = list)
        assertEquals(SUPPORTED, listOnly.state(LIST_APPS))
        assertEquals(NEEDS_PERMISSION, listOnly.state(WATCH))
        assertEquals(NEEDS_PERMISSION, listOnly.state(LAUNCH))

        val launchOnly = evidence(permission = launch)
        assertEquals(SUPPORTED, launchOnly.state(LAUNCH))
        assertEquals(SUPPORTED, launchOnly.state(WATCH))
        assertEquals(NEEDS_PERMISSION, launchOnly.state(LIST_APPS))

        val viewOnly = evidence(permission = view)
        assertEquals(SUPPORTED, viewOnly.state(WATCH))
        assertEquals(NEEDS_PERMISSION, viewOnly.state(LAUNCH))
    }

    @Test
    fun eachInputAndClipboardDirectionIsItsOwnBit() {
        val some = evidence(permission = controller or keyboard or clipboardSet)
        assertEquals(SUPPORTED, some.state(CONTROLLER_INPUT))
        assertEquals(SUPPORTED, some.state(KEYBOARD_INPUT))
        assertEquals(NEEDS_PERMISSION, some.state(NovaHostFeature.MOUSE_INPUT))
        assertEquals(SUPPORTED, some.state(CLIPBOARD_SEND))
        assertEquals(NEEDS_PERMISSION, some.state(CLIPBOARD_RECEIVE))
    }

    @Test
    fun aHostThatReportsNoPermissionsKeepsUsualBehaviourForEveryPermission() {
        val stock = evidence(permission = null)
        for (feature in NovaHostFeature.entries.filter { it.isPermission && it != HOST_COMMANDS }) {
            assertEquals(feature.name, NOT_REPORTED, stock.state(feature))
        }
        assertNull("nothing is withheld, so the menu names nothing", NovaHostCapabilitySnapshot(stock, true, 1L).headline)
    }

    @Test
    fun anUnpairedReplyAnswersNothingAboutPermissions() {
        // Even a reply with bits says nothing for a device the host has not paired.
        val unpaired = evidence(permission = 0L, paired = false)
        assertEquals(PAIR_FIRST, unpaired.state(LAUNCH))
        assertEquals(PAIR_FIRST, unpaired.state(WATCH))
        assertEquals(PAIR_FIRST, unpaired.state(HOST_COMMANDS))
        assertEquals(PAIR_FIRST, evidence(paired = false).state(VIRTUAL_DISPLAY))
        for (feature in NovaHostFeature.entries) {
            assertEquals("missing fields on an unpaired reply: $feature", PAIR_FIRST, evidence(paired = false).state(feature))
            assertEquals("reported fields cannot skip pairing: $feature", PAIR_FIRST,
                evidence(paired = false, commands = 2, vdCapable = true, vdReady = true).state(feature))
        }
    }

    @Test
    fun hostCommandsNeedThePermissionAndSomethingToRun() {
        assertEquals(NOT_REPORTED, evidence().state(HOST_COMMANDS))
        assertEquals("a host without permissions that lists commands offers them", SUPPORTED, evidence(commands = 2).state(HOST_COMMANDS))
        assertEquals(NEEDS_PERMISSION, evidence(permission = launch, commands = 2).state(HOST_COMMANDS))
        assertEquals(NONE_SET_UP, evidence(permission = serverCommand).state(HOST_COMMANDS))
        assertEquals(SUPPORTED, evidence(permission = serverCommand, commands = 1).state(HOST_COMMANDS))
    }

    @Test
    fun virtualDisplayFollowsWhatTheHostSaysOfItAndItsDriver() {
        assertEquals(NOT_REPORTED, evidence().state(VIRTUAL_DISPLAY))
        assertEquals(NOT_OFFERED, evidence(vdCapable = false).state(VIRTUAL_DISPLAY))
        assertEquals(HOST_SETUP, evidence(vdCapable = true, vdReady = false).state(VIRTUAL_DISPLAY))
        assertEquals(SUPPORTED, evidence(vdCapable = true, vdReady = true).state(VIRTUAL_DISPLAY))
        assertEquals("offered does not confirm driver readiness", NOT_REPORTED, evidence(vdCapable = true).state(VIRTUAL_DISPLAY))
    }

    @Test
    fun theHeadlineIsTheFirstWithheldOfLaunchWatchAndList() {
        assertEquals(LAUNCH, NovaHostCapabilitySnapshot(evidence(permission = view or list), true, 1L).headline)
        // Both launch and watch are withheld here; launch is deliberately first. A launch
        // grant also implies watch, so watch can never outrank an allowed launch in this enum.
        assertEquals(LAUNCH, NovaHostCapabilitySnapshot(evidence(permission = list), true, 1L).headline)
        assertEquals(LIST_APPS, NovaHostCapabilitySnapshot(evidence(permission = launch), true, 1L).headline)
        assertNull(NovaHostCapabilitySnapshot(evidence(permission = launch or list), true, 1L).headline)
        assertNull("pairing comes before permissions", NovaHostCapabilitySnapshot(evidence(permission = 0L, paired = false), true, 1L).headline)
    }

    @Test
    fun malformedFieldsReadAsNotReported() {
        val parsed = NovaHostEvidence.fromServerInfoFields(
            paired = true,
            permission = "lots",
            virtualDisplayCapable = "maybe",
            virtualDisplayDriverReady = "",
            serverCommands = listOf("", "  "),
        )
        assertNull(parsed.permission)
        assertNull(parsed.virtualDisplayCapable)
        assertNull(parsed.virtualDisplayDriverReady)
        assertEquals(0, parsed.serverCommandCount)

        assertNull("negative", NovaHostEvidence.parsePermission("-1"))
        assertNull("wider than 32 bits", NovaHostEvidence.parsePermission("4294967296"))
        assertEquals(0xFFFFFFFFL, NovaHostEvidence.parsePermission(" 4294967295 "))
        assertEquals(true, NovaHostEvidence.parseFlag("1"))
        assertEquals(false, NovaHostEvidence.parseFlag("FALSE"))
    }

    @Test
    fun storedEvidenceRoundTripsAndRejectsDamage() {
        val original = evidence(permission = view or launch, vdCapable = true, vdReady = false, commands = 3)
        assertEquals(original, NovaHostEvidence.fromJson(original.toJson()))
        assertEquals(evidence(), NovaHostEvidence.fromJson(evidence().toJson()))

        val outOfRange = original.toJson().put("permission", 1L shl 40)
        assertNull(NovaHostEvidence.fromJson(outOfRange))
        val missing = original.toJson().apply { remove("paired") }
        assertNull(NovaHostEvidence.fromJson(missing))
        val negative = original.toJson().put("commands", -1)
        assertNull(NovaHostEvidence.fromJson(negative))
        assertNull(NovaHostEvidence.fromJson(null))
    }
}
