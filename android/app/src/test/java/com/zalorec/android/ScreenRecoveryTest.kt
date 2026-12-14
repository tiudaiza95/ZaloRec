package com.zalorec.android

import android.view.WindowManager.LayoutParams
import com.zalorec.android.service.RecordingOverlay
import com.zalorec.android.util.CallLifecyclePolicy
import com.zalorec.android.util.CallSignals
import com.zalorec.android.util.SilenceRecovery
import org.junit.Assert.*
import org.junit.Test

class ScreenRecoveryTest {
    @Test fun screenOffNeverConsumesAttemptAndWakeStartsFullDelay() {
        val policy = SilenceRecovery(true)
        assertTrue(policy.update(0, false, true).logSilence)
        assertFalse(policy.update(250, false, true).logSilence)
        assertFalse(policy.beginRetry(13_000, false, true))
        assertTrue(policy.hadWarning)
        val wake = policy.update(14_000, true, true)
        assertTrue(wake.refreshOverlay)
        assertFalse(wake.retryDue)
        assertFalse(policy.update(14_250, true, true).refreshOverlay)
        assertFalse(policy.beginRetry(15_999, true, true))
        assertTrue(policy.beginRetry(16_000, true, true))
        assertFalse(policy.hadWarning)
        policy.update(17_000, true, true)
        assertFalse(policy.beginRetry(20_000, true, true))
    }

    @Test fun temporaryRecoveryClearsLiveAlertButPreservesWarningForSavedAudio() {
        val policy = SilenceRecovery(false)
        policy.update(0, false, true)
        policy.update(10_000, true, true)
        assertFalse(policy.update(11_900, true, false).warning)
        assertTrue(policy.hadWarning)
        assertFalse(policy.beginRetry(12_000, true, true))
        assertFalse(policy.beginRetry(13_999, true, true))
    }

    @Test fun powerButtonBetweenPollAndStopAbortsSplitAndResetsTimer() {
        val policy = SilenceRecovery(true)
        policy.update(0, true, true)
        assertTrue(policy.update(2_000, true, true).retryDue)
        assertFalse(policy.beginRetry(2_001, false, true))
        assertTrue(policy.update(2_500, true, true).refreshOverlay)
        assertFalse(policy.beginRetry(4_499, true, true))
        assertTrue(policy.beginRetry(4_500, true, true))
    }

    @Test fun lastMomentAudioRecoveryCancelsRetry() {
        val policy = SilenceRecovery(true)
        policy.update(0, true, true)
        assertTrue(policy.update(2_000, true, true).retryDue)
        assertFalse(policy.beginRetry(2_010, true, false))
        assertFalse(policy.beginRetry(3_000, true, true))
        assertTrue(policy.beginRetry(5_000, true, true))
    }

    @Test fun wakingWithoutSilenceStillRefreshesOnce() {
        val policy = SilenceRecovery(false)
        assertTrue(policy.update(0, true, false).refreshOverlay)
        assertFalse(policy.update(250, true, false).refreshOverlay)
        assertFalse(policy.hadWarning)
    }

    @Test fun overlayKeepsScreenOnOnlyWhileAttachedAndIgnoresLateTicks() {
        val removed = mutableListOf<Int>()
        val overlay = RecordingOverlay<Int> { removed.add(it) }
        assertNull(overlay.show(false) { error("idle") })
        overlay.start()
        val expected = LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE or
            LayoutParams.FLAG_KEEP_SCREEN_ON
        overlay.show(false) { assertEquals(expected, it); 1 }
        assertTrue(overlay.attached)
        overlay.show(false) { error("duplicate") }
        overlay.show(true) { assertEquals(listOf(1), removed); assertEquals(expected, it); 2 }
        overlay.stop()
        overlay.stop()
        assertFalse(overlay.attached)
        assertEquals(listOf(1, 2), removed)
        assertNull(overlay.show(true) { error("late tick") })
    }

    @Test fun failedRefreshLeavesNoScreenHold() {
        var removed = 0
        val overlay = RecordingOverlay<Int> { removed++ }
        overlay.start()
        overlay.show(false) { 1 }
        assertThrows(IllegalStateException::class.java) { overlay.show(true) { error("attach") } }
        overlay.stop()
        assertEquals(1, removed)
        assertFalse(overlay.attached)
    }

    @Test fun shortAudioDropoutKeepsPendingInspectionButNeverStartsByItself() {
        val gap = CallSignals(false, false, false, false, false, true)
        assertTrue(CallLifecyclePolicy.canWaitForStart(gap, false, 400))
        assertFalse(CallLifecyclePolicy.shouldStartAutoRecord(gap))
        assertFalse(CallLifecyclePolicy.canWaitForStart(gap, false, 450))
        assertFalse(CallLifecyclePolicy.canWaitForStart(gap, true, 0))
        assertFalse(CallLifecyclePolicy.canWaitForStart(gap.copy(hasEndedUiSignal = true), false, 0))
        assertFalse(CallLifecyclePolicy.canWaitForStart(gap.copy(isRingingOnlyUi = true), false, 0))
    }
}
