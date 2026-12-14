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

    fun blockedAction(automatic: Boolean, connected: Boolean) = when {
        !automatic -> BlockedAction.SHOW_ERROR
        connected -> BlockedAction.ACCESSIBILITY
        else -> BlockedAction.PROMPT
    }

    fun needsAccessibility(sdk: Int, connected: Boolean) = sdk >= 34 && !connected

    fun shouldDiscardShortSegment(automatic: Boolean, enabled: Boolean, durationSec: Double, minSeconds: Int) =
        automatic && enabled && durationSec < minSeconds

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
