package com.zalorec.android

import com.zalorec.android.util.CallLifecyclePolicy
import com.zalorec.android.util.ConnectionDecision
import com.zalorec.android.util.PauseAction
import com.zalorec.android.util.PauseMode
import com.zalorec.android.util.PausePolicy
import org.junit.Assert.*
import org.junit.Test

class PausePolicyTest {
    private val flags = listOf(false, true)
    private val entries = listOf(null, false, true)

    @Test fun confirmedOffIsIndependentOfMicAndNotificationSetup() {
        for (listed in entries) for (connected in flags) for (busy in flags)
            for (waiting in flags) for (mic in flags) for (auto in flags) {
                val mode = PausePolicy.resolve(true, listed, connected, busy, mic, auto, waiting)
                if (listed == false && !connected && !busy) {
                    assertEquals(PauseMode.OFF, mode)
                    assertEquals(PauseAction.RESUME, mode.action)
                } else {
                    assertEquals(if (waiting) PauseMode.STOPPING else PauseMode.CHECK_SETTINGS, mode)
                    assertEquals(if (waiting) PauseAction.WAIT else PauseAction.REVIEW, mode.action)
                }
            }
    }

    @Test fun onlyConnectedEnabledReadyRecorderGetsAnActiveTile() {
        for (listed in entries) for (connected in flags) for (busy in flags)
            for (mic in flags) for (auto in flags) {
                val mode = PausePolicy.resolve(false, listed, connected, busy, mic, auto, false)
                assertEquals(listed == true && connected && mic && auto, mode == PauseMode.ON)
                assertEquals(listed == false && !connected && !busy, mode == PauseMode.SETUP)
                assertEquals(listed != false || connected || busy, mode.action == PauseAction.PAUSE)
            }
        assertEquals("Đang bật", PauseMode.ON.tileLabel)
        assertEquals("Đang tắt", PauseMode.OFF.tileLabel)
        assertNotEquals(PauseMode.OFF.tileLabel, PauseMode.STOPPING.tileLabel)
    }

    @Test fun staleBindingCannotOverrideAPauseEvenWithTheSettingStillOn() {
        for (listed in entries) for (confirmed in flags) {
            assertEquals(ConnectionDecision.ACCEPT, PausePolicy.onBind(false, confirmed, listed))
            val expected = if (confirmed && listed == true) ConnectionDecision.RESUME else ConnectionDecision.DISABLE
            assertEquals(expected, PausePolicy.onBind(true, confirmed, listed))
        }
    }

    @Test fun lockedTileNeverReversesItsActionAfterUnlock() {
        for (request in PauseAction.entries) for (current in PauseMode.entries) {
            val action = PausePolicy.actionAfterUnlock(request, current)
            assertEquals(if (request == current.action) request else PauseAction.WAIT, action)
        }
    }

    @Test fun everyStandbyAndRecordingEntryPointObeysPause() {
        for (auto in flags) for (mic in flags) for (connected in flags) {
            assertFalse(CallLifecyclePolicy.shouldRunStandby(mic, auto, connected, true))
            assertEquals(mic && auto && !connected,
                CallLifecyclePolicy.shouldRunStandby(mic, auto, connected, false))
            for (automatic in flags) {
                assertFalse(CallLifecyclePolicy.canStartRecording(automatic, auto, true))
                assertEquals(!automatic || auto, CallLifecyclePolicy.canStartRecording(automatic, auto, false))
            }
        }
    }

    @Test fun deliberatePausePreservesEvenASubSecondAutomaticSegment() {
        for (duration in listOf(0.2, 4.99, 5.0, 12.0)) {
            assertFalse(CallLifecyclePolicy.shouldDiscardShortSegment(true, true, duration, 5, true))
            assertEquals(duration < 5.0, CallLifecyclePolicy.shouldDiscardShortSegment(true, true, duration, 5))
        }
    }
}
