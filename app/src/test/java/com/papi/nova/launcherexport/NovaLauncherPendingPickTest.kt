package com.papi.nova.launcherexport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The folder picker's pending launcher (#349 P2): kept in the screen's saved state past process
 * death, used once, and only for the library's own host.
 */
class NovaLauncherPendingPickTest {
    private val host = "11111111-2222-3333-4444-555555555555"
    private val otherHost = "99999999-8888-7777-6666-555555555555"

    /** What a SavedStateHandle keeps; copying it is what survives process death. */
    private class SavedState(val values: MutableMap<String, String> = HashMap()) : NovaLauncherPendingPick.Store {
        override fun get(key: String): String? = values[key]

        override fun set(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }

        fun afterProcessDeath() = SavedState(HashMap(values))
    }

    @Test
    fun theLauncherAPickerWasOpenedForSurvivesProcessDeath() {
        val before = SavedState()
        NovaLauncherPendingPick(before, host).begin(NovaLauncherTarget.ES_DE, NovaLauncherFolderRole.ES_DE)

        val restored = NovaLauncherPendingPick(before.afterProcessDeath(), host)

        assertEquals(NovaLauncherTarget.ES_DE to NovaLauncherFolderRole.ES_DE, restored.take())
        assertNull("a result is matched once", restored.take())
    }

    @Test
    fun anotherHostsPendingPickIsNeverUsed() {
        val state = SavedState()
        NovaLauncherPendingPick(state, host).begin(NovaLauncherTarget.BEACON, NovaLauncherFolderRole.ENTRIES)

        assertNull(NovaLauncherPendingPick(state.afterProcessDeath(), otherHost).take())
        val pending = NovaLauncherPendingPick(state, otherHost)
        assertNull(pending.take())
        assertTrue("and it is cleared, not left to match later", state.values.isEmpty())
    }

    @Test
    fun theHostIsComparedAsAUuid() {
        val state = SavedState()
        NovaLauncherPendingPick(state, host.uppercase()).begin(NovaLauncherTarget.PEGASUS, NovaLauncherFolderRole.ENTRIES)
        assertEquals(NovaLauncherTarget.PEGASUS to NovaLauncherFolderRole.ENTRIES, NovaLauncherPendingPick(state, host).take())
    }

    @Test
    fun nothingPendingOrADamagedRecordMatchesNothing() {
        assertNull(NovaLauncherPendingPick(SavedState(), host).take())

        val damaged = SavedState(
            hashMapOf(
                NovaLauncherPendingPick.KEY_HOST to host,
                NovaLauncherPendingPick.KEY_TARGET to "steam",
                NovaLauncherPendingPick.KEY_ROLE to "ENTRIES",
            ),
        )
        assertNull(NovaLauncherPendingPick(damaged, host).take())
        assertTrue(damaged.values.isEmpty())

        val noRole = SavedState(hashMapOf(NovaLauncherPendingPick.KEY_HOST to host, NovaLauncherPendingPick.KEY_TARGET to "beacon"))
        assertNull(NovaLauncherPendingPick(noRole, host).take())
    }

    @Test
    fun abandoningAPickClearsIt() {
        val state = SavedState()
        val pending = NovaLauncherPendingPick(state, host)
        pending.begin(NovaLauncherTarget.DAIJISHO, NovaLauncherFolderRole.ENTRIES)
        pending.clear()
        assertNull(NovaLauncherPendingPick(state.afterProcessDeath(), host).take())
    }
}
