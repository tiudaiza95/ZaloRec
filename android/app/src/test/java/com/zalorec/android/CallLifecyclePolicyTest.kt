package com.zalorec.android

import com.zalorec.android.util.CallLifecyclePolicy
import com.zalorec.android.util.CallSignals
import com.zalorec.android.util.OngoingDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallLifecyclePolicyTest {

    @Test
    fun neverStartsDuringRingtoneEvenWithVoipAudioOrControls() {
        val ringing = CallSignals(
            hasActiveCallUi = false,
            hasEndedUiSignal = false,
            isRingingOnlyUi = true,
            hasVoipPlayback = true,
            hasExternalVoipMic = true,
            inCommMode = true
        )
        assertFalse(CallLifecyclePolicy.shouldStartAutoRecord(ringing))
    }

    @Test
    fun startsOnceCallConnectsWithActiveUiOrExternalMic() {
        val connected = CallSignals(
            hasActiveCallUi = true,
            hasEndedUiSignal = false,
            isRingingOnlyUi = false,
            hasVoipPlayback = true,
            hasExternalVoipMic = true,
            inCommMode = true
        )
        assertTrue(CallLifecyclePolicy.shouldStartAutoRecord(connected))
    }

    @Test
    fun keepsRecordingDuringScreenOffWhenVoipPlaybackOrExternalMicIsActive() {
        val screenOffDuringCall = CallSignals(
            hasActiveCallUi = false,
            hasEndedUiSignal = false,
            isRingingOnlyUi = false,
            hasVoipPlayback = true,
            hasExternalVoipMic = false,
            inCommMode = true
        )
        assertEquals(
            OngoingDecision.KEEP_RECORDING,
            CallLifecyclePolicy.evaluateOngoingCall(screenOffDuringCall, elapsedWithoutEvidenceMs = 10_000L)
        )
    }

    @Test
    fun autoStopsWithinGracePeriodEvenWhenCommModeIsStuckTrue() {
        val stuckCommModeAfterHangup = CallSignals(
            hasActiveCallUi = false,
            hasEndedUiSignal = false,
            isRingingOnlyUi = false,
            hasVoipPlayback = false,
            hasExternalVoipMic = false,
            inCommMode = true
        )
        assertEquals(
            OngoingDecision.KEEP_RECORDING,
            CallLifecyclePolicy.evaluateOngoingCall(stuckCommModeAfterHangup, elapsedWithoutEvidenceMs = 1500L)
        )
        assertEquals(
            OngoingDecision.STOP_GRACE_EXPIRED,
            CallLifecyclePolicy.evaluateOngoingCall(stuckCommModeAfterHangup, elapsedWithoutEvidenceMs = 3000L)
        )
    }

    @Test
    fun stopsImmediatelyOnCallEndedText() {
        val ended = CallSignals(
            hasActiveCallUi = false,
            hasEndedUiSignal = true,
            isRingingOnlyUi = false,
            hasVoipPlayback = true,
            hasExternalVoipMic = true,
            inCommMode = true
        )
        assertEquals(
            OngoingDecision.STOP_IMMEDIATELY,
            CallLifecyclePolicy.evaluateOngoingCall(ended, elapsedWithoutEvidenceMs = 0L)
        )
    }
}
