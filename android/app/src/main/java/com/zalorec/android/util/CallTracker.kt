package com.zalorec.android.util

import com.zalorec.android.model.CallDetectionResult
import com.zalorec.android.model.CallDirection
import com.zalorec.android.model.CallType

/** Main-thread state scoped to one Zalo call. Never attribute unrelated VoIP to Zalo. */
internal class CallTracker {
    private var incoming = false
    private var ringing = false
    private var lastRing = 0L
    private var connected = false
    private var lastConnection = 0L
    private var lostAt: Long? = null
    var caller = ""
        private set
    var type = CallType.VOICE
        private set
    val direction get() = if (incoming) CallDirection.INCOMING else CallDirection.OUTGOING
    val watching get() = ringing || connected

    fun reset() {
        ringing = false
        incoming = false
        connected = false
        caller = ""
        type = CallType.VOICE
        lostAt = null
    }

    fun update(
        now: Long, ui: CallDetectionResult?, screenOn: Boolean, locked: Boolean,
        playback: Boolean, mic: Boolean, comm: Boolean, recording: Boolean
    ): CallSignals {
        val hidden = !screenOn || locked
        val active = ui?.isActiveCall == true
        val ring = ui?.isRingingOnly == true
        val ended = ui?.isEndedSignal == true
        if (ended) {
            reset()
            return CallSignals(false, true, false, playback, mic, comm)
        }
        if (ring && !recording && connected && !(incoming && mic)) reset()
        if (ring && !connected) {
            if (!ringing || ui.incoming != incoming) reset()
            ringing = true
            incoming = ui.incoming
            lastRing = now
        }
        val ringTimeout = if (incoming) 45_000L else 3_000L
        if (ringing && now - lastRing > ringTimeout) reset()

        if (ui != null && (active || ring)) {
            if (active && ui.incoming) incoming = true
            if (CallTitleParser.isBetterCallerName(caller, ui.callerName)) caller = ui.callerName
            if (ui.callType == CallType.GROUP_VIDEO || !type.isVideo) type = ui.callType
        }

        // An incoming ring may outlive the last visible frame (proximity, keyguard, heads-up).
        // Never apply that override to an outgoing ring, even if it already has WebRTC audio.
        val answeredHidden = ringing && incoming && mic && (hidden || !ring)
        // A fresh root is often just a FrameLayout. A first-seconds counter is
        // meaningful here only after this tracker already observed a call window.
        val counterAfterCallUi = watching && !ring && ui?.hasTimer == true
        val confirmed = counterAfterCallUi ||
            active && (!ringing || incoming || ui.hasTimer || mic && (playback || comm))
        if (confirmed || answeredHidden || recording) {
            connected = true
            ringing = false
            if (confirmed || answeredHidden) lastConnection = now
        }
        val activeUi = confirmed && !hidden
        val signals = CallSignals(activeUi, false, ringing, playback, mic, comm)
        if (!recording && connected && !signals.hasRealCallEvidence && now - lastConnection >= 3000L) reset()
        return signals
    }

    fun canStart(signals: CallSignals, manualStop: Boolean): Boolean =
        connected && CallLifecyclePolicy.shouldStartAutoRecord(signals, manualStop)

    fun ongoing(now: Long, signals: CallSignals): OngoingDecision {
        if (signals.hasRealCallEvidence) lostAt = null
        else if (lostAt == null) lostAt = now
        return CallLifecyclePolicy.evaluateOngoingCall(signals, now - (lostAt ?: now))
    }
}
