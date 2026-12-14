package com.zalorec.android.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import com.zalorec.android.data.AppSettings
import com.zalorec.android.model.CallType
import com.zalorec.android.util.CallLifecyclePolicy
import com.zalorec.android.util.CallSignals
import com.zalorec.android.util.CallTitleParser
import com.zalorec.android.util.OngoingDecision
import java.lang.ref.WeakReference

/**
 * AccessibilityService providing:
 * 1) Zalo Voice / Video / Group Video call detection (caller name + call connect + immediate call end),
 * 2) Multi-signal audio playback/recording detection (`USAGE_VOICE_COMMUNICATION` & external `VOICE_COMMUNICATION`),
 * 3) A compact non-blocking `TYPE_ACCESSIBILITY_OVERLAY` recording indicator pill so Android 10–16
 *    grants concurrent microphone capture (`VOICE_RECOGNITION`) without silencing call audio.
 */
class ZaloCallAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var lastInspectMs: Long = 0L
    private var cachedCallerName: String = ""
    private var cachedCallType: CallType = CallType.VOICE

    private var hasActiveCallUi: Boolean = false
    private var hasEndedUiSignal: Boolean = false
    private var isRingingOnlyUi: Boolean = false

    private var lastUiUpdateMs: Long = 0L
    private var lastRealEvidenceMs: Long = 0L
    private var evidenceLostSinceMs: Long = 0L
    private var pendingStartRunnable: Runnable? = null

    private var overlayView: TextView? = null

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!RecordingSessionController.isAutomaticNow()) {
                removeOverlaySafely()
                return
            }
            val snap = VoipAudioMonitor.refreshSnapshot(this@ZaloCallAccessibilityService)
            val now = System.currentTimeMillis()
            // Accessibility UI flags older than 3s without fresh Zalo call window events expire cleanly
            val freshActiveUi = hasActiveCallUi && (now - lastUiUpdateMs < UI_STALE_MS)
            val signals = buildSignals(snap, activeUiOverride = freshActiveUi)

            if (signals.hasRealCallEvidence) {
                lastRealEvidenceMs = now
                evidenceLostSinceMs = 0L
            } else if (evidenceLostSinceMs == 0L) {
                evidenceLostSinceMs = now
            }

            val lostMs = if (evidenceLostSinceMs == 0L) 0L else (now - evidenceLostSinceMs)
            val decision = CallLifecyclePolicy.evaluateOngoingCall(
                signals = signals,
                elapsedWithoutEvidenceMs = lostMs,
                graceMs = CallLifecyclePolicy.DEFAULT_END_GRACE_MS
            )

            when (decision) {
                OngoingDecision.STOP_IMMEDIATELY,
                OngoingDecision.STOP_GRACE_EXPIRED -> {
                    stopAutoRecording()
                    return
                }
                OngoingDecision.KEEP_RECORDING -> {
                    handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isServiceConnected = true
        activeInstanceRef = WeakReference(this)
        RecordingSessionController.setAccessibilityConnected(true)
        CallRecordingService.stopStandby(this)
        VoipAudioMonitor.attach(this, VoipAudioMonitor.MonitorOwner.ACCESSIBILITY) { snap ->
            handleAudioCallbackStateChange(snap)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val evt = event ?: return
        val evtPkg = evt.packageName?.toString().orEmpty()
        val settings = AppSettings(this)

        val isZaloEvt = isZaloPackage(evtPkg)
        if (!isZaloEvt && !RecordingSessionController.isAutomaticNow()) {
            return
        }

        val now = System.currentTimeMillis()
        if (evt.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            now - lastInspectMs < CONTENT_THROTTLE_MS
        ) {
            return
        }
        lastInspectMs = now

        if (!settings.autoRecordZalo && !RecordingSessionController.isAutomaticNow()) {
            return
        }

        val collected = collectZaloWindowTexts(evtPkg)
        if (collected.texts.isEmpty()) {
            if (!isZaloEvt && RecordingSessionController.isAutomaticNow()) {
                hasActiveCallUi = false
            }
            return
        }

        val pkg = collected.packageName.ifEmpty { evtPkg }
        val className = evt.className?.toString().orEmpty()
        val snap = VoipAudioMonitor.refreshSnapshot(this)
        val detection = CallTitleParser.analyzeZaloScreen(
            packageName = pkg,
            className = className,
            visibleTexts = collected.texts,
            isInCommunicationMode = snap.inCommMode
        )

        lastUiUpdateMs = now
        hasActiveCallUi = detection.isActiveCall
        hasEndedUiSignal = detection.isEndedSignal
        isRingingOnlyUi = detection.isRingingOnly

        if (detection.callerName.isNotBlank() &&
            CallTitleParser.isBetterCallerName(cachedCallerName, detection.callerName)
        ) {
            cachedCallerName = detection.callerName
        }
        if (detection.isRingingOnly || detection.isActiveCall) {
            if (detection.callType.isVideo || cachedCallType == CallType.VOICE) {
                cachedCallType = detection.callType
            }
        }

        val signals = buildSignals(snap)
        RecordingSessionController.syncManualStopWithCallSignals(signals)

        if (detection.isEndedSignal) {
            cancelPendingStart()
            cachedCallerName = ""
            if (RecordingSessionController.isAutomaticNow()) {
                stopAutoRecording()
            }
            return
        }

        if (detection.isRingingOnly) {
            cancelPendingStart()
            return
        }

        if (CallLifecyclePolicy.shouldStartAutoRecord(
                signals,
                manualStoppedInCurrentCall = RecordingSessionController.isManualStoppedInCurrentCall()
            )
        ) {
            lastRealEvidenceMs = now
            evidenceLostSinceMs = 0L
            if (!RecordingSessionController.isRecordingNow() && settings.autoRecordZalo) {
                scheduleConnectedAutoStart()
            } else if (RecordingSessionController.isAutomaticNow()) {
                RecordingSessionController.updateLiveCallInfo(
                    cachedCallerName.ifBlank { detection.callerName },
                    detection.callType
                )
            }
        }
    }

    override fun onInterrupt() {
        cancelPendingStart()
        handler.removeCallbacks(watchdogRunnable)
        removeOverlaySafely()
    }

    override fun onDestroy() {
        isServiceConnected = false
        activeInstanceRef = null
        cancelPendingStart()
        handler.removeCallbacks(watchdogRunnable)
        VoipAudioMonitor.detach(this, VoipAudioMonitor.MonitorOwner.ACCESSIBILITY)
        RecordingSessionController.setAccessibilityConnected(false)
        RecordingSessionController.releaseWakeLockSafely()
        removeOverlaySafely()
        super.onDestroy()
    }

    private fun handleManualStopRequested() {
        handler.post {
            cancelPendingStart()
            handler.removeCallbacks(watchdogRunnable)
            evidenceLostSinceMs = 0L
            hasActiveCallUi = false
            removeOverlaySafely()
        }
    }

    private fun scheduleConnectedAutoStart() {
        if (pendingStartRunnable != null) return
        val task = Runnable {
            pendingStartRunnable = null
            if (!AppSettings(this).autoRecordZalo || RecordingSessionController.isRecordingNow()) return@Runnable
            val snap = VoipAudioMonitor.refreshSnapshot(this)
            val signals = buildSignals(snap)
            RecordingSessionController.syncManualStopWithCallSignals(signals)
            if (!CallLifecyclePolicy.shouldStartAutoRecord(
                    signals,
                    manualStoppedInCurrentCall = RecordingSessionController.isManualStoppedInCurrentCall()
                )
            ) return@Runnable

            val caller = cachedCallerName.ifBlank { "Cuộc gọi Zalo" }
            val type = cachedCallType
            startAutoRecordingNow(caller, type)
        }
        pendingStartRunnable = task
        // Wait 900ms after connect so Zalo's WebRTC VOICE_COMMUNICATION stream initializes cleanly first
        handler.postDelayed(task, CONNECT_SETTLE_DELAY_MS)
    }

    private fun cancelPendingStart() {
        pendingStartRunnable?.let { handler.removeCallbacks(it) }
        pendingStartRunnable = null
    }

    private fun startAutoRecordingNow(callerName: String, callType: CallType) {
        // Show compact visible Accessibility overlay pill BEFORE starting capture so Android 10–16
        // AudioPolicyService sees the AccessibilityService UI on top during concurrent recording.
        showOverlaySafely(0L, false)

        val res = RecordingSessionController.startRecording(this, true, callerName, callType)
        if (res.isFailure) {
            removeOverlaySafely()
            return
        }

        evidenceLostSinceMs = 0L
        lastRealEvidenceMs = System.currentTimeMillis()
        CallRecordingService.resetNotificationRateLimit()
        CallRecordingService.postOrUpdateOngoingNotification(
            this,
            RecordingUiState(
                isRecording = true,
                isAutomatic = true,
                callerName = callerName,
                callType = callType
            ),
            force = true
        )

        RecordingSessionController.setOnTickCallback { state ->
            CallRecordingService.postOrUpdateOngoingNotification(this, state, force = false)
            if (state.elapsedSec >= 0L) {
                showOverlaySafely(state.elapsedSec, state.osSilencedWarning)
            }
        }

        handler.removeCallbacks(watchdogRunnable)
        handler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
    }

    private fun stopAutoRecording() {
        cancelPendingStart()
        handler.removeCallbacks(watchdogRunnable)
        cachedCallerName = ""
        cachedCallType = CallType.VOICE
        hasActiveCallUi = false
        hasEndedUiSignal = false
        isRingingOnlyUi = false
        evidenceLostSinceMs = 0L

        removeOverlaySafely()
        RecordingSessionController.setOnTickCallback(null)
        val savedItem = RecordingSessionController.stopAndSave()
        CallRecordingService.resetNotificationRateLimit()
        CallRecordingService.cancelNotification(this, CallRecordingService.NOTIF_ID_RECORDING)
        if (savedItem != null) {
            CallRecordingService.postRecordingSavedNotification(this, savedItem)
        }
    }

    private fun handleAudioCallbackStateChange(snap: VoipAudioMonitor.AudioCallSnapshot) {
        val signals = buildSignals(snap)
        RecordingSessionController.syncManualStopWithCallSignals(signals)
        if (RecordingSessionController.isAutomaticNow()) {
            if (signals.hasRealCallEvidence) {
                lastRealEvidenceMs = System.currentTimeMillis()
                evidenceLostSinceMs = 0L
            } else if (evidenceLostSinceMs == 0L) {
                evidenceLostSinceMs = System.currentTimeMillis()
            }
        } else if (AppSettings(this).autoRecordZalo && !RecordingSessionController.isRecordingNow()) {
            if (CallLifecyclePolicy.shouldStartAutoRecord(
                    signals,
                    manualStoppedInCurrentCall = RecordingSessionController.isManualStoppedInCurrentCall()
                )
            ) {
                scheduleConnectedAutoStart()
            }
        }
    }

    private fun buildSignals(
        snap: VoipAudioMonitor.AudioCallSnapshot,
        activeUiOverride: Boolean = hasActiveCallUi
    ): CallSignals {
        return CallSignals(
            hasActiveCallUi = activeUiOverride,
            hasEndedUiSignal = hasEndedUiSignal,
            isRingingOnlyUi = isRingingOnlyUi,
            hasVoipPlayback = snap.hasVoipPlayback,
            hasExternalVoipMic = snap.hasExternalVoipMic,
            inCommMode = snap.inCommMode
        )
    }

    private fun showOverlaySafely(elapsedSec: Long, isSilenced: Boolean) {
        handler.post {
            try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val density = resources.displayMetrics.density
                val statusBarResId = resources.getIdentifier("status_bar_height", "dimen", "android")
                val statusBarPx = if (statusBarResId > 0) {
                    resources.getDimensionPixelSize(statusBarResId)
                } else {
                    (28 * density).toInt()
                }
                val tv = overlayView ?: TextView(this).apply {
                    textSize = 12f
                    alpha = 0.90f
                    setTextColor(Color.WHITE)
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    val padH = (10 * density).toInt()
                    val padV = (4 * density).toInt()
                    setPadding(padH, padV, padH, padV)
                    background = GradientDrawable().apply {
                        cornerRadius = 18f * density
                        setColor(Color.parseColor("#CCDC2626"))
                    }
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.END
                        x = (10 * density).toInt()
                        y = statusBarPx + (6 * density).toInt()
                    }
                    wm.addView(this, params)
                    overlayView = this
                }
                val timer = CallTitleParser.formatDuration(elapsedSec.toDouble())
                tv.text = if (isSilenced) {
                    "● Ghi $timer ⚠ Loa ngoài"
                } else {
                    "● Ghi Zalo $timer"
                }
            } catch (_: Exception) {
            }
        }
    }

    fun removeOverlaySafely() {
        val detachTask = Runnable {
            val tv = overlayView ?: return@Runnable
            overlayView = null
            try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                if (tv.isAttachedToWindow) {
                    wm.removeViewImmediate(tv)
                } else {
                    wm.removeView(tv)
                }
            } catch (_: IllegalArgumentException) {
            } catch (_: Exception) {
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detachTask.run()
        } else {
            handler.post(detachTask)
        }
    }

    private data class CollectedWindowTexts(
        val packageName: String,
        val texts: List<String>
    )

    private fun collectZaloWindowTexts(preferredPkg: String): CollectedWindowTexts {
        val result = ArrayList<String>(36)
        var detectedPkg = preferredPkg
        var budget = MAX_NODES

        val roots = ArrayList<AccessibilityNodeInfo>(4)
        rootInActiveWindow?.let { r ->
            if (isZaloPackage(r.packageName?.toString().orEmpty())) {
                if (detectedPkg.isEmpty()) detectedPkg = r.packageName?.toString().orEmpty()
                roots.add(r)
            }
        }

        runCatching {
            windows?.forEach { win ->
                val winRoot = win.root ?: return@forEach
                val winPkg = winRoot.packageName?.toString().orEmpty()
                if (isZaloPackage(winPkg) && roots.none { it == winRoot }) {
                    if (detectedPkg.isEmpty()) detectedPkg = winPkg
                    roots.add(winRoot)
                }
            }
        }

        for (root in roots) {
            if (budget <= 0) break
            budget = traverseNodeBfs(root, result, budget)
        }
        return CollectedWindowTexts(detectedPkg, result)
    }

    private fun traverseNodeBfs(
        root: AccessibilityNodeInfo,
        out: MutableList<String>,
        remainingBudget: Int
    ): Int {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var budget = remainingBudget

        while (queue.isNotEmpty() && budget > 0) {
            val node = queue.removeFirst()
            budget--
            val text = node.text?.toString()?.trim()
            if (!text.isNullOrEmpty() && text.length <= 100) {
                out.add(text)
            }
            val desc = node.contentDescription?.toString()?.trim()
            if (!desc.isNullOrEmpty() && desc.length <= 100 && desc != text) {
                out.add(desc)
            }
            val count = node.childCount
            for (i in 0 until count) {
                node.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return budget
    }

    private fun isZaloPackage(pkg: String): Boolean {
        return pkg.contains("zalo", ignoreCase = true) || pkg.contains("zavi", ignoreCase = true)
    }

    companion object {
        private const val CONTENT_THROTTLE_MS = 350L
        private const val CONNECT_SETTLE_DELAY_MS = 900L
        private const val WATCHDOG_INTERVAL_MS = 1000L
        private const val UI_STALE_MS = 3500L
        private const val MAX_NODES = 120

        @Volatile
        var isServiceConnected: Boolean = false
            private set

        private var activeInstanceRef: WeakReference<ZaloCallAccessibilityService>? = null

        fun hideActiveOverlay() {
            activeInstanceRef?.get()?.removeOverlaySafely()
        }

        fun onManualStopRequested() {
            activeInstanceRef?.get()?.handleManualStopRequested()
        }
    }
}
