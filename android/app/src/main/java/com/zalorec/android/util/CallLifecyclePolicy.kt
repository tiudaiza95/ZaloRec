package com.zalorec.android.util

enum class OngoingDecision {
    KEEP_RECORDING,
    STOP_IMMEDIATELY,
    STOP_GRACE_EXPIRED
}

enum class ReacquireAction {
    DISCARD_SILENT_AND_RESTART,
    PRESERVE_SEGMENT_AND_RESTART
}

data class CallSignals(
    val hasActiveCallUi: Boolean,
    val hasEndedUiSignal: Boolean,
    val isRingingOnlyUi: Boolean,
    val hasVoipPlayback: Boolean,
    val hasExternalVoipMic: Boolean,
    val inCommMode: Boolean
) {
    val hasRealCallEvidence: Boolean
        get() = hasActiveCallUi || hasVoipPlayback || hasExternalVoipMic
}

/**
 * Pure state-transition policy for automatic Zalo VoIP call start & stop.
 * Deliberately excludes raw `MODE_IN_COMMUNICATION` from keeping a recording alive alone
 * so speakerphone / Bluetooth route locks can never leave a call stuck recording after hangup.
 */
object CallLifecyclePolicy {

    // Two missed polls plus up to one interval before the first miss (< 3 s).
    const val WATCHDOG_MS = 900L
    const val DEFAULT_END_GRACE_MS = 1700L

    fun shouldStartAutoRecord(
        signals: CallSignals,
        manualStoppedInCurrentCall: Boolean = false
    ): Boolean {
        if (manualStoppedInCurrentCall || signals.hasEndedUiSignal || signals.isRingingOnlyUi) return false
        return signals.hasActiveCallUi ||
            signals.hasExternalVoipMic ||
            (signals.hasVoipPlayback && signals.inCommMode)
    }

    // Keep the scheduled inspection through short WebRTC route changes. A missing
    // signal never authorizes a start: the runnable must confirm a live call again.
    fun canWaitForStart(
        signals: CallSignals, manualStop: Boolean, missingMs: Long, pendingIncoming: Boolean = false
    ) = !manualStop && !signals.hasEndedUiSignal && missingMs < START_GAP_MS &&
        (!signals.isRingingOnlyUi || pendingIncoming)

    const val START_GAP_MS = 450L

    fun blockedAction(automatic: Boolean, connected: Boolean) = when {
        !automatic -> BlockedAction.SHOW_ERROR
        connected -> BlockedAction.ACCESSIBILITY
        else -> BlockedAction.PROMPT
    }

    fun needsAccessibility(sdk: Int, connected: Boolean) = sdk >= 34 && !connected

    fun shouldRunStandby(
        hasMic: Boolean,
        autoRecord: Boolean,
        accessibilityConnected: Boolean,
        bankSafePaused: Boolean
    ): Boolean = hasMic && autoRecord && !accessibilityConnected && !bankSafePaused

    fun canStartRecording(automatic: Boolean, autoRecord: Boolean, bankSafePaused: Boolean) =
        !bankSafePaused && (!automatic || autoRecord)

    fun shouldDiscardShortSegment(
        automatic: Boolean, enabled: Boolean, durationSec: Double, minSeconds: Int,
        bankSafePaused: Boolean = false
    ) = !bankSafePaused && automatic && enabled && durationSec < minSeconds

    fun shouldClearManualStop(signals: CallSignals): Boolean {
        return signals.hasEndedUiSignal || (!signals.hasRealCallEvidence && !signals.inCommMode)
    }

    fun decideReacquireAction(hadNonZeroAudio: Boolean): ReacquireAction {
        return if (hadNonZeroAudio) {
            ReacquireAction.PRESERVE_SEGMENT_AND_RESTART
        } else {
            ReacquireAction.DISCARD_SILENT_AND_RESTART
        }
    }

    fun evaluateOngoingCall(
        signals: CallSignals,
        elapsedWithoutEvidenceMs: Long,
        graceMs: Long = DEFAULT_END_GRACE_MS
    ): OngoingDecision {
        if (signals.hasEndedUiSignal) {
            return OngoingDecision.STOP_IMMEDIATELY
        }
        if (signals.hasRealCallEvidence) {
            return OngoingDecision.KEEP_RECORDING
        }
        return if (elapsedWithoutEvidenceMs >= graceMs) {
            OngoingDecision.STOP_GRACE_EXPIRED
        } else {
            OngoingDecision.KEEP_RECORDING
        }
    }
}

enum class BlockedAction { ACCESSIBILITY, PROMPT, SHOW_ERROR }

/** One instance per recording. Time spent non-interactive never counts toward recovery. */
internal class SilenceRecovery(private var screenWasOn: Boolean) {
    private var silentSince: Long? = null
    private var interactiveSilenceSince: Long? = null
    private var attempted = false
    var hadWarning = false
        private set

    data class Sample(
        val refreshOverlay: Boolean,
        val logSilence: Boolean,
        val warning: Boolean,
        val retryDue: Boolean
    )

    fun update(now: Long, screenOn: Boolean, silenced: Boolean): Sample {
        val woke = !screenWasOn && screenOn
        val log = silenced && (silentSince == null || screenWasOn && !screenOn)
        screenWasOn = screenOn
        if (!silenced) {
            silentSince = null
            interactiveSilenceSince = null
            return Sample(woke, false, false, false)
        }
        val since = silentSince ?: now
        silentSince = since
        val warning = now - since >= 2_000L
        hadWarning = hadWarning || warning
        interactiveSilenceSince = if (screenOn) interactiveSilenceSince ?: now else null
        val due = interactiveSilenceSince?.let { now - it >= 2_000L } == true
        return Sample(woke, log, warning, !attempted && due)
    }

    // Recheck the power and microphone states immediately before touching the old file.
    fun beginRetry(now: Long, screenOn: Boolean, silenced: Boolean): Boolean {
        if (!update(now, screenOn, silenced).retryDue) return false
        attempted = true
        silentSince = null
        interactiveSilenceSince = null
        hadWarning = false
        return true
    }
}
