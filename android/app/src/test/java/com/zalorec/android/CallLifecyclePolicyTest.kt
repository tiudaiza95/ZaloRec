package com.zalorec.android

import android.content.pm.ServiceInfo
import android.os.Build
import com.zalorec.android.service.CallRecordingService
import com.zalorec.android.service.VoipAudioMonitor
import com.zalorec.android.service.VoipAudioMonitor.MonitorOwner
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
    fun accessibilityKeepsPriorityAndOnlyLiveStandbyCanResume() {
        val listeners = VoipAudioMonitor.Listeners()
        val snap = VoipAudioMonitor.AudioCallSnapshot(false, false, false)
        val received = mutableListOf<String>()
        listeners.attach(MonitorOwner.STANDBY_FALLBACK) { received.add("old") }
        listeners.attach(MonitorOwner.ACCESSIBILITY) { received.add("accessibility") }
        listeners.current?.invoke(snap)
        listeners.attach(MonitorOwner.STANDBY_FALLBACK) { received.add("standby") }
        listeners.current?.invoke(snap)
        listeners.detach(MonitorOwner.ACCESSIBILITY)
        listeners.current?.invoke(snap)
        listeners.attach(MonitorOwner.ACCESSIBILITY) { received.add("accessibility") }
        listeners.detach(MonitorOwner.STANDBY_FALLBACK)
        listeners.current?.invoke(snap)
        listeners.detach(MonitorOwner.ACCESSIBILITY)
        assertEquals(listOf("accessibility", "accessibility", "standby", "accessibility"), received)
        assertEquals(null, listeners.current)
    }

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

    @Test
    fun shortSegmentCutoffAppliesOnlyToAutomaticRecordingsWithFilterEnabled() {
        assertTrue(CallLifecyclePolicy.shouldDiscardShortSegment(true, true, 4.99, 5))
        assertFalse(CallLifecyclePolicy.shouldDiscardShortSegment(true, true, 5.0, 5))
        assertFalse(CallLifecyclePolicy.shouldDiscardShortSegment(false, true, 1.0, 5))
        assertFalse(CallLifecyclePolicy.shouldDiscardShortSegment(true, false, 1.0, 5))
    }

    @Test
    fun manualStopSurvivesLastAudioCallbackUntilModeIsIdleWithoutUi() {
        var blocked = true
        val listeners = VoipAudioMonitor.Listeners()
        val calls = mutableListOf<Boolean>()
        val evaluate: (VoipAudioMonitor.AudioCallSnapshot) -> Unit = { snap ->
            val signals = CallSignals(false, false, false, snap.hasVoipPlayback,
                snap.hasExternalVoipMic, snap.inCommMode)
            if (CallLifecyclePolicy.shouldClearManualStop(signals)) blocked = false
            calls.add(CallLifecyclePolicy.shouldStartAutoRecord(signals, blocked))
        }
        listeners.attach(MonitorOwner.ACCESSIBILITY, evaluate)
        listeners.attach(MonitorOwner.STANDBY_FALLBACK) { error("Standby stole the callback") }
        listeners.current!!.invoke(VoipAudioMonitor.AudioCallSnapshot(true, true, true))
        listeners.current!!.invoke(VoipAudioMonitor.AudioCallSnapshot(false, false, true))
        assertTrue(blocked)
        evaluate(VoipAudioMonitor.AudioCallSnapshot(false, false, false))
        assertFalse(blocked)
        listeners.current!!.invoke(VoipAudioMonitor.AudioCallSnapshot(true, true, true))
        assertEquals(listOf(false, false, false, true), calls)
    }

    @Test
    fun bankSafePausedAlwaysDisablesStandbyFallback() {
        assertTrue(CallLifecyclePolicy.shouldRunStandby(true, true, false, false))
        assertFalse(CallLifecyclePolicy.shouldRunStandby(true, true, false, true))
        assertFalse(CallLifecyclePolicy.shouldRunStandby(true, true, true, false))
        assertFalse(CallLifecyclePolicy.shouldRunStandby(false, true, false, false))
        assertFalse(CallLifecyclePolicy.shouldRunStandby(true, false, false, false))
    }
}
