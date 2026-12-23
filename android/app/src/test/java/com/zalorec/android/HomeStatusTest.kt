package com.zalorec.android

import com.zalorec.android.ui.HomeAction
import com.zalorec.android.ui.homeStatus
import com.zalorec.android.util.PauseAction
import com.zalorec.android.util.PauseMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeStatusTest {
    @Test
    fun primaryActionFollowsTheTileAndWidgetWhenMicrophoneIsAvailable() {
        for (mode in PauseMode.entries) {
            val status = homeStatus(mode, true, true, true, true)
            val action = when (status.primary) {
                HomeAction.PAUSE -> PauseAction.PAUSE
                HomeAction.RESUME, HomeAction.ENABLE -> PauseAction.RESUME
                HomeAction.WAIT -> PauseAction.WAIT
                HomeAction.ACCESSIBILITY -> PauseAction.REVIEW
                HomeAction.MICROPHONE, HomeAction.NOTIFICATIONS -> error("Wrong primary action for $mode")
            }
            assertEquals(mode.action, action)
        }
    }

    @Test
    fun staleButtonsCannotUndoATileOrSystemSettingsChange() {
        val on = homeStatus(PauseMode.ON, true, false, true, true)
        val stopping = homeStatus(PauseMode.STOPPING, true, false, true, true)
        val off = homeStatus(PauseMode.OFF, true, false, true, false)
        assertTrue(on.accepts(HomeAction.PAUSE))
        assertTrue(on.accepts(HomeAction.NOTIFICATIONS))
        assertFalse(on.accepts(off.primary))
        assertFalse(off.accepts(on.primary))
        assertFalse(off.accepts(HomeAction.NOTIFICATIONS))
        assertTrue(off.accepts(HomeAction.RESUME))
        for (action in HomeAction.entries) assertFalse(stopping.accepts(action))
    }

    @Test
    fun notificationsNeverReplaceTheMainPauseButton() {
        val ready = homeStatus(PauseMode.ON, true, true, true, true)
        assertEquals(HomeAction.PAUSE, ready.primary)
        assertNull(ready.secondary)
        assertTrue(ready.showRecorder)
        val muted = homeStatus(PauseMode.ON, true, false, true, true)
        assertEquals(ready.copy(secondary = HomeAction.NOTIFICATIONS), muted)
    }

    @Test
    fun pauseHidesRecorderAndSetupUntilShutdownIsConfirmed() {
        val transitions = listOf(
            PauseMode.STOPPING to HomeAction.WAIT,
            PauseMode.CHECK_SETTINGS to HomeAction.ACCESSIBILITY,
            PauseMode.OFF to HomeAction.RESUME
        )
        for ((mode, action) in transitions) {
            for (bits in 0..15) {
                val status = homeStatus(mode, bits and 1 != 0, bits and 2 != 0, bits and 4 != 0, bits and 8 != 0)
                assertEquals(action, status.primary)
                assertNull(status.secondary)
                assertFalse(status.showRecorder)
                assertEquals(mode == PauseMode.OFF, status.title == R.string.home_off)
            }
        }
    }

    @Test
    fun initialSetupRequiresMicThenAccessibility() {
        val mic = homeStatus(PauseMode.SETUP, false, true, true, false)
        assertEquals(HomeAction.MICROPHONE, mic.primary)
        assertFalse(mic.showRecorder)
        val setup = homeStatus(PauseMode.SETUP, true, true, true, false)
        assertEquals(HomeAction.ENABLE, setup.primary)
        assertTrue(setup.showRecorder)
    }

    @Test
    fun incompleteSetupNeverHidesPauseForLiveServicesOrAnOngoingRecording() {
        val missingMic = homeStatus(PauseMode.INACTIVE, false, false, true, true)
        val autoOff = homeStatus(PauseMode.INACTIVE, true, true, false, true)
        val standby = homeStatus(PauseMode.INACTIVE, true, true, true, false)
        val unbound = homeStatus(PauseMode.INACTIVE, true, true, true, true)
        for (status in listOf(missingMic, autoOff, standby, unbound)) {
            assertEquals(HomeAction.PAUSE, status.primary)
            assertTrue(status.showRecorder)
        }
        assertEquals(HomeAction.MICROPHONE, missingMic.secondary)
        assertNull(autoOff.secondary)
        assertEquals(HomeAction.ACCESSIBILITY, standby.secondary)
        assertEquals(HomeAction.ACCESSIBILITY, unbound.secondary)
        assertEquals(R.string.home_setup_accessibility, standby.detail)
        assertEquals(R.string.home_unbound, unbound.detail)
    }
}
