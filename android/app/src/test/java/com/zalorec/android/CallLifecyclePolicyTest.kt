package com.zalorec.android

import android.content.pm.ServiceInfo
import android.os.Build
import com.zalorec.android.service.CallRecordingService
import com.zalorec.android.util.CallLifecyclePolicy
import com.zalorec.android.util.CallSignals
import com.zalorec.android.util.OngoingDecision
import com.zalorec.android.util.ReacquireAction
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

    @Test
    fun manualStopBlocksAutoRestartUntilCallActuallyEnds() {
        val ongoing = CallSignals(
            hasActiveCallUi = true,
            hasEndedUiSignal = false,
            isRingingOnlyUi = false,
            hasVoipPlayback = true,
            hasExternalVoipMic = true,
            inCommMode = true
        )
        assertFalse(CallLifecyclePolicy.shouldStartAutoRecord(ongoing, manualStoppedInCurrentCall = true))
        assertFalse(CallLifecyclePolicy.shouldClearManualStop(ongoing))

        val lingeringCommOnly = ongoing.copy(
            hasActiveCallUi = false,
            hasVoipPlayback = false,
            hasExternalVoipMic = false,
            inCommMode = true
        )
        assertFalse(CallLifecyclePolicy.shouldClearManualStop(lingeringCommOnly))

        val fullyIdle = lingeringCommOnly.copy(inCommMode = false)
        assertTrue(CallLifecyclePolicy.shouldClearManualStop(fullyIdle))

        val explicitEnded = ongoing.copy(hasEndedUiSignal = true)
        assertTrue(CallLifecyclePolicy.shouldClearManualStop(explicitEnded))
    }

    @Test
    fun reacquireNeverDeletesPreviouslyCapturedNonZeroAudio() {
        assertEquals(
            ReacquireAction.PRESERVE_SEGMENT_AND_RESTART,
            CallLifecyclePolicy.decideReacquireAction(hadNonZeroAudio = true)
        )
        assertEquals(
            ReacquireAction.DISCARD_SILENT_AND_RESTART,
            CallLifecyclePolicy.decideReacquireAction(hadNonZeroAudio = false)
        )
    }

    @Test
    fun foregroundServiceTypeSeparatesStandbyFromMicrophoneRecording() {
        assertEquals(0, CallRecordingService.resolveForegroundServiceType(Build.VERSION_CODES.P, false))
        assertEquals(0, CallRecordingService.resolveForegroundServiceType(Build.VERSION_CODES.TIRAMISU, false))
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            CallRecordingService.resolveForegroundServiceType(Build.VERSION_CODES.UPSIDE_DOWN_CAKE, false)
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            CallRecordingService.resolveForegroundServiceType(Build.VERSION_CODES.R, true)
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            CallRecordingService.resolveForegroundServiceType(Build.VERSION_CODES.UPSIDE_DOWN_CAKE, true)
        )
    }
}
