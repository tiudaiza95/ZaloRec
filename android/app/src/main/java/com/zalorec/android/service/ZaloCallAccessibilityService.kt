package com.zalorec.android.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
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
    private var hasVoipPlayback: Boolean = false
    private var hasExternalVoipMic: Boolean = false

    private var lastUiUpdateMs: Long = 0L
    private var lastRealEvidenceMs: Long = 0L
    private var evidenceLostSinceMs: Long = 0L
    private var pendingStartRunnable: Runnable? = null

    private var overlayView: TextView? = null
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!RecordingSessionController.isAutomaticNow()) {
                removeOverlaySafely()
                return
            }
            refreshAudioCallbacksSnapshot()
            val now = System.currentTimeMillis()
            // Accessibility UI flags older than 3s without fresh Zalo call window events expire cleanly
            val freshActiveUi = hasActiveCallUi && (now - lastUiUpdateMs < UI_STALE_MS)
            val signals = buildSignals(activeUiOverride = freshActiveUi)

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
        CallRecordingService.stopStandby(this)
        registerAudioCallbacks()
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
        val detection = CallTitleParser.analyzeZaloScreen(
            packageName = pkg,
            className = className,
            visibleTexts = collected.texts,
            isInCommunicationMode = isInCommunicationMode()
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

        refreshAudioCallbacksSnapshot()
        val signals = buildSignals()

        if (CallLifecyclePolicy.shouldStartAutoRecord(signals)) {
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
        unregisterAudioCallbacks()
        removeOverlaySafely()
        super.onDestroy()
    }

    private fun scheduleConnectedAutoStart() {
        if (pendingStartRunnable != null) return
        val task = Runnable {
            pendingStartRunnable = null
            if (!AppSettings(this).autoRecordZalo || RecordingSessionController.isRecordingNow()) return@Runnable
            refreshAudioCallbacksSnapshot()
            val signals = buildSignals()
            if (!CallLifecyclePolicy.shouldStartAutoRecord(signals)) return@Runnable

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

    private fun registerAudioCallbacks() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val pbCb = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                    hasVoipPlayback = configs?.any { cfg ->
                        cfg.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
                    } == true
                    handleAudioCallbackStateChange()
                }
            }
            playbackCallback = pbCb
            runCatching { am.registerAudioPlaybackCallback(pbCb, handler) }
        }

        val recCb = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                hasExternalVoipMic = hasExternalVoiceCommRecording(configs)
                handleAudioCallbackStateChange()
            }
        }
        recordingCallback = recCb
        runCatching { am.registerAudioRecordingCallback(recCb, handler) }
    }

    private fun unregisterAudioCallbacks() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            playbackCallback?.let { runCatching { am.unregisterAudioPlaybackCallback(it) } }
            playbackCallback = null
        }
        recordingCallback?.let { runCatching { am.unregisterAudioRecordingCallback(it) } }
        recordingCallback = null
    }

    private fun refreshAudioCallbacksSnapshot() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            hasVoipPlayback = runCatching {
                am.activePlaybackConfigurations.any { cfg ->
                    cfg.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
                }
            }.getOrDefault(false)
        }
        hasExternalVoipMic = runCatching {
            hasExternalVoiceCommRecording(am.activeRecordingConfigurations)
        }.getOrDefault(false)
    }

    private fun hasExternalVoiceCommRecording(configs: List<AudioRecordingConfiguration>?): Boolean {
        if (configs.isNullOrEmpty()) return false
        val ownSource = RecordingSessionController.activeCaptureSourceCode()
        return configs.any { cfg ->
            val src = cfg.clientAudioSource
            src == MediaRecorder.AudioSource.VOICE_COMMUNICATION && src != ownSource
        }
    }

    private fun handleAudioCallbackStateChange() {
        if (RecordingSessionController.isAutomaticNow()) {
            val signals = buildSignals()
            if (signals.hasRealCallEvidence) {
                lastRealEvidenceMs = System.currentTimeMillis()
                evidenceLostSinceMs = 0L
            } else if (evidenceLostSinceMs == 0L) {
                evidenceLostSinceMs = System.currentTimeMillis()
            }
        } else if (AppSettings(this).autoRecordZalo && !RecordingSessionController.isRecordingNow()) {
            val signals = buildSignals()
            if (CallLifecyclePolicy.shouldStartAutoRecord(signals)) {
                scheduleConnectedAutoStart()
            }
        }
    }

    private fun buildSignals(activeUiOverride: Boolean = hasActiveCallUi): CallSignals {
        return CallSignals(
            hasActiveCallUi = activeUiOverride,
            hasEndedUiSignal = hasEndedUiSignal,
            isRingingOnlyUi = isRingingOnlyUi,
            hasVoipPlayback = hasVoipPlayback,
            hasExternalVoipMic = hasExternalVoipMic,
            inCommMode = isInCommunicationMode()
        )
    }

    private fun isInCommunicationMode(): Boolean {
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.mode == AudioManager.MODE_IN_COMMUNICATION || am.mode == AudioManager.MODE_IN_CALL
        } catch (_: Exception) {
            false
        }
    }

    private fun showOverlaySafely(elapsedSec: Long, isSilenced: Boolean) {
        handler.post {
            try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val density = resources.displayMetrics.density
                val tv = overlayView ?: TextView(this).apply {
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    val padH = (12 * density).toInt()
                    val padV = (5 * density).toInt()
                    setPadding(padH, padV, padH, padV)
                    background = GradientDrawable().apply {
                        cornerRadius = 20f * density
                        setColor(Color.parseColor("#E6DC2626"))
                    }
                    setOnClickListener {
                        stopAutoRecording()
                    }
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                        y = (10 * density).toInt()
                    }
                    wm.addView(this, params)
                    overlayView = this
                }
                val timer = CallTitleParser.formatDuration(elapsedSec.toDouble())
                tv.text = if (isSilenced) {
                    "● Ghi ($timer) ⚠ Bật loa ngoài"
                } else {
                    "● Đang ghi Zalo $timer (Chạm dừng)"
                }
            } catch (_: Exception) {
            }
        }
    }

    fun removeOverlaySafely() {
        handler.post {
            val tv = overlayView ?: return@post
            overlayView = null
            runCatching {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm.removeViewImmediate(tv)
            }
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
    }
}
