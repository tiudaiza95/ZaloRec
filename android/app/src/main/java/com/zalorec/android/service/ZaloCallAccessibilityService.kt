package com.zalorec.android.service

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.Notification
import android.os.PowerManager
import android.os.SystemClock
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
import com.zalorec.android.util.CallLifecyclePolicy
import com.zalorec.android.util.CallTracker
import com.zalorec.android.model.CallDetectionResult
import com.zalorec.android.model.CallDirection
import com.zalorec.android.util.CallTitleParser
import com.zalorec.android.util.OngoingDecision
import com.zalorec.android.util.PermissionHelper
import java.lang.ref.WeakReference

/** Observe only Zalo windows. Show a visible recording indicator for accessibility capture. */
class ZaloCallAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var lastInspectMs: Long = 0L
    private val tracker = CallTracker()
    private var pendingStartRunnable: Runnable? = null
    private var restoreStandby = false
    private var startFailed = false
    private var missingStartSince: Long? = null
    private var pendingIncoming = false
    private var speakerTapAttempted = false
    private val overlay = RecordingOverlay<TextView> { view ->
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        try {
            wm.removeViewImmediate(view)
        } catch (_: IllegalArgumentException) {
            // WindowManager has already removed this view.
        } catch (_: Exception) {
            DiagnosticLog.event(LogEvent.overlayErr)
            runCatching {
                val params = view.layoutParams as WindowManager.LayoutParams
                params.flags = params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
                wm.updateViewLayout(view, params)
            }
            runCatching { wm.removeView(view) }
        }
    }
    private var watchdogQueued = false
    private val watchdogRunnable = Runnable {
        watchdogQueued = false
        inspect(Sample.watchdog)
    }

    private fun watch() {
        if (watchdogQueued) return
        watchdogQueued = true
        handler.postDelayed(watchdogRunnable, CallLifecyclePolicy.WATCHDOG_MS)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isServiceConnected = true
        activeInstanceRef = WeakReference(this)
        DiagnosticLog.init(filesDir)
        DiagnosticLog.event(LogEvent.accessibilityOn)
        AppSettings(this).bankSafePaused = false
        ZaloRecTileService.requestRefresh(this)
        restoreStandby = restoreStandby || RecordingSessionController.isStandbyActiveNow()
        RecordingSessionController.setAccessibilityConnected(true)
        if (!RecordingSessionController.isRecordingNow()) CallRecordingService.stopStandby(this)
        VoipAudioMonitor.attach(this, VoipAudioMonitor.MonitorOwner.ACCESSIBILITY) {
            inspect(Sample.audio, snapshot = it)
        }
        inspect(Sample.event)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val evt = event ?: return
        if (!CallTitleParser.isZaloPackage(evt.packageName?.toString().orEmpty())) return
        val now = SystemClock.elapsedRealtime()
        if (evt.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            now - lastInspectMs < CONTENT_THROTTLE_MS) return
        lastInspectMs = now
        inspect(Sample.event, evt)
    }

    private fun inspect(
        source: Sample, event: AccessibilityEvent? = null,
        snapshot: VoipAudioMonitor.AudioCallSnapshot? = null
    ) {
        if (activeInstanceRef?.get() !== this) return
        val recording = RecordingSessionController.isAutomaticNow()
        if (!AppSettings(this).autoRecordZalo || !PermissionHelper.hasMicPermission(this)) {
            if (recording) stopAutoRecording(if (!PermissionHelper.hasMicPermission(this))
                StopReason.permission else StopReason.disabled)
            cancelPendingStart()
            tracker.reset()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val snap = snapshot ?: VoipAudioMonitor.refreshSnapshot(this)
        val screenOn = getSystemService(PowerManager::class.java).isInteractive
        val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val window = runCatching { scanWindows(event, snap.inCommMode) }.getOrNull()
        val notification = if (!recording) runCatching { incomingNotification(event) }.getOrNull() else null
        val ui = if (window?.isActiveCall == true) window else notification ?: window
        val signals = tracker.update(now, ui, screenOn, locked, snap.hasVoipPlayback,
            snap.hasExternalVoipMic, snap.inCommMode, recording)
        RecordingSessionController.syncManualStopWithCallSignals(signals)
        val manual = RecordingSessionController.isManualStoppedInCurrentCall()
        DiagnosticLog.detection(source, window != null, ui?.chatScreen == true, tracker.type,
            signals, manual, screenOn)

        if (!tracker.watching || signals.isRingingOnlyUi) startFailed = false
        if (recording) {
            cancelPendingStart()
            RecordingSessionController.updateCallEvidence(signals)
            when (tracker.ongoing(now, signals)) {
                OngoingDecision.STOP_IMMEDIATELY -> {
                    stopAutoRecording(if (ui?.chatScreen == true) StopReason.chat else StopReason.ended)
                    return
                }
                OngoingDecision.STOP_GRACE_EXPIRED -> {
                    stopAutoRecording(StopReason.grace)
                    return
                }
                OngoingDecision.KEEP_RECORDING ->
                    RecordingSessionController.updateLiveCallInfo(tracker.caller, tracker.type, tracker.direction)
            }
        } else if (!startFailed && !RecordingSessionController.isRecordingNow() &&
            tracker.canStart(signals, manual)) {
            missingStartSince = null
            if (source == Sample.pending) {
                pendingStartRunnable = null
                startAutoRecordingNow()
            } else scheduleConnectedAutoStart()
        } else if (pendingStartRunnable != null) {
            val since = missingStartSince ?: now
            missingStartSince = since
            if (startFailed || RecordingSessionController.isRecordingNow() || !tracker.watching ||
                !CallLifecyclePolicy.canWaitForStart(signals, manual, now - since,
                    pendingIncoming && tracker.direction == CallDirection.INCOMING)) {
                cancelPendingStart()
            } else if (source == Sample.pending) {
                // One final inspection if the 900 ms deadline falls inside an audio dropout.
                handler.postDelayed(requireNotNull(pendingStartRunnable),
                    CallLifecyclePolicy.START_GAP_MS - (now - since))
            }
        }
        if (tracker.watching || manual || pendingStartRunnable != null || recording) watch()
    }

    // Require a call notification with an incoming label or answer/decline controls.
    // Never parse arbitrary message notifications or System UI window text.
    private fun incomingNotification(event: AccessibilityEvent?): CallDetectionResult? {
        if (event?.eventType != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) return null
        val n = event.parcelableData as? Notification ?: return null
        if (n.category != Notification.CATEGORY_CALL) return null
        val titles = n.actions.orEmpty().mapNotNull { it.title?.toString() }
        val callLabel = n.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val result = CallTitleParser.analyzeZaloScreen(event.packageName.toString(), "", titles + callLabel, false)
        if (!result.incoming || !result.isRingingOnly) return null
        val title = n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        return result.copy(callerName = CallTitleParser.extractBestCaller(listOf(title)))
    }

    override fun onInterrupt() {
        cancelPendingStart()
        removeOverlaySafely()
        if (RecordingSessionController.isAutomaticNow()) {
            if (PermissionHelper.hasNotificationPermission(this)) watch()
            else stopAutoRecording(StopReason.disconnected)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        removeOverlaySafely()
        if (activeInstanceRef?.get() === this) {
            isServiceConnected = false
            activeInstanceRef = null
            DiagnosticLog.event(LogEvent.accessibilityOff)
            VoipAudioMonitor.detach(this, VoipAudioMonitor.MonitorOwner.ACCESSIBILITY)
            RecordingSessionController.setAccessibilityConnected(false)
            if (RecordingSessionController.isAutomaticNow() && !RecordingSessionController.ownedByService()) {
                stopAutoRecording(StopReason.disconnected)
            }
            if (restoreStandby && !AppSettings(this).bankSafePaused && !RecordingSessionController.isRecordingNow()) {
                CallRecordingService.startStandby(applicationContext)
            }
            ZaloRecTileService.requestRefresh(applicationContext)
        }
        RecordingSessionController.releaseWakeLockSafely()
        super.onDestroy()
    }

    private fun performDisableForBanking() {
        val action = Runnable {
            restoreStandby = false
            cancelPendingStart()
            tracker.reset()
            removeOverlaySafely()
            DiagnosticLog.event(LogEvent.bankPause)
            runCatching { disableSelf() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run()
        else handler.post(action)
    }

    private fun handleManualStopRequested() {
        cancelPendingStart()
        removeOverlaySafely()
        if (RecordingSessionController.isManualStoppedInCurrentCall()) watch()
    }

    private fun scheduleConnectedAutoStart() {
        if (pendingStartRunnable != null) return
        pendingIncoming = tracker.direction == CallDirection.INCOMING
        DiagnosticLog.event(LogEvent.scheduleStart)
        val task = Runnable {
            // Re-read both the real window and the audio graph after settling.
            inspect(Sample.pending)
        }
        pendingStartRunnable = task
        handler.postDelayed(task, CONNECT_SETTLE_DELAY_MS)
    }

    private fun cancelPendingStart() {
        missingStartSince = null
        pendingStartRunnable?.let {
            handler.removeCallbacks(it)
            DiagnosticLog.event(LogEvent.cancelStart)
        }
        pendingStartRunnable = null
    }

    private fun startAutoRecordingNow() {
        val caller = tracker.caller.ifBlank { "Cuộc gọi Zalo" }
        val type = tracker.type
        speakerTapAttempted = false
        overlay.start()
        showOverlaySafely(0L, false)
        if (!overlay.attached && !PermissionHelper.hasNotificationPermission(this)) {
            removeOverlaySafely()
            DiagnosticLog.event(LogEvent.startErr)
            RecordingSessionController.postErrorNotice("Hãy bật thông báo để hiển thị trạng thái ghi âm.")
            startFailed = true
            return
        }
        val res = try {
            RecordingSessionController.startRecording(this, true, caller, type, tracker.direction)
        } catch (e: Exception) {
            DiagnosticLog.event(LogEvent.startErr)
            RecordingSessionController.postErrorNotice("Không thể bắt đầu ghi âm.")
            Result.failure(e)
        }
        if (res.isFailure) {
            startFailed = true
            removeOverlaySafely()
            return
        }
        CallRecordingService.resetNotificationRateLimit()
        CallRecordingService.postOrUpdateOngoingNotification(this,
            RecordingUiState(isRecording = true, isAutomatic = true, callerName = caller, callType = type),
            force = true)
        RecordingSessionController.setOnTickCallback { state ->
            if (!state.isRecording) {
                startFailed = true
                removeOverlaySafely()
                CallRecordingService.cancelNotification(this, CallRecordingService.NOTIF_ID_RECORDING)
            } else {
                CallRecordingService.postOrUpdateOngoingNotification(this, state)
                showOverlaySafely(state.elapsedSec, state.osSilencedWarning, state.refreshOverlay)
                if (state.needsSpeakerUiTap && !speakerTapAttempted) {
                    speakerTapAttempted = true
                    runCatching { tryTapZaloSpeakerButton() }
                }
                if (!overlay.attached && !PermissionHelper.hasNotificationPermission(this)) {
                    startFailed = true
                    stopAutoRecording(StopReason.disconnected)
                }
            }
        }
        watch()
    }

    private fun stopAutoRecording(reason: StopReason) {
        cancelPendingStart()
        speakerTapAttempted = false
        tracker.reset()
        removeOverlaySafely()
        if (!RecordingSessionController.isAutomaticNow()) return
        DiagnosticLog.stop(reason)
        if (CallRecordingService.finishOwnedRecording()) return
        RecordingSessionController.setOnTickCallback(null)
        val saved = RecordingSessionController.stopAndSave()
        CallRecordingService.resetNotificationRateLimit()
        CallRecordingService.cancelNotification(this, CallRecordingService.NOTIF_ID_RECORDING)
        if (saved != null) CallRecordingService.postRecordingSavedNotification(this, saved)
    }

    private fun showOverlaySafely(elapsedSec: Long, isSilenced: Boolean, refresh: Boolean = false) {
        if (!isServiceConnected) return
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val density = resources.displayMetrics.density
            val tv = overlay.show(refresh) { flags ->
                TextView(this).apply {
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
                        flags,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.END
                        x = (10 * density).toInt()
                        y = (6 * density).toInt()
                    }
                    wm.addView(this, params)
                }
            } ?: return
            val timer = CallTitleParser.formatDuration(elapsedSec.toDouble())
            tv.text = if (isSilenced) {
                "● Ghi $timer ⚠ Loa ngoài"
            } else {
                "● Ghi Zalo $timer"
            }
        } catch (_: Exception) {
            removeOverlaySafely()
            DiagnosticLog.event(LogEvent.overlayErr)
        }
    }

    private fun removeOverlaySafely() {
        if (Looper.myLooper() == Looper.getMainLooper()) overlay.stop()
        else handler.post { overlay.stop() }
    }

    private fun tryTapZaloSpeakerButton() {
        if (!isServiceConnected || !RecordingSessionController.isAutomaticNow() ||
            !AppSettings(this).autoSpeakerphone
        ) return
        val roots = linkedMapOf<Int, AccessibilityNodeInfo>()
        fun add(root: AccessibilityNodeInfo?) {
            if (root != null && CallTitleParser.isZaloPackage(root.packageName?.toString().orEmpty())) {
                roots.putIfAbsent(root.windowId, root)
            }
        }
        runCatching { add(rootInActiveWindow) }
        runCatching { windows.forEach { add(it.root) } }
        for (root in roots.values) {
            if (!root.refresh()) continue
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var budget = MAX_NODES
            while (queue.isNotEmpty() && budget-- > 0) {
                val node = queue.removeFirst()
                if (node.isVisibleToUser &&
                    (CallTitleParser.isSpeakerButtonLabel(node.text?.toString()) ||
                        CallTitleParser.isSpeakerButtonLabel(node.contentDescription?.toString()))
                ) {
                    var target: AccessibilityNodeInfo? = node
                    var hops = 0
                    while (target != null && !target.isClickable && hops < 3) {
                        target = target.parent
                        hops++
                    }
                    if (target != null && target.isClickable) {
                        if (!target.isSelected && !target.isChecked && !node.isSelected && !node.isChecked) {
                            if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                                DiagnosticLog.event(LogEvent.speakerUiTap)
                            }
                        }
                        return
                    }
                }
                for (i in 0 until minOf(node.childCount, budget - queue.size)) {
                    node.getChild(i)?.let { queue.addLast(it) }
                }
            }
        }
    }

    private fun scanWindows(event: AccessibilityEvent?, comm: Boolean): CallDetectionResult? {
        // Do not concatenate the chat underneath a floating call with its controls.
        val roots = linkedMapOf<Int, AccessibilityNodeInfo>()
        fun add(root: AccessibilityNodeInfo?) {
            if (root != null && CallTitleParser.isZaloPackage(root.packageName?.toString().orEmpty())) {
                roots.putIfAbsent(root.windowId, root)
            }
        }
        runCatching { add(rootInActiveWindow) }
        runCatching { windows.forEach { add(it.root) } }
        var best: CallDetectionResult? = null
        for (root in roots.values) {
            if (!root.refresh()) continue
            val texts = ArrayList<String>(32)
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var budget = MAX_NODES
            var editor = false
            while (queue.isNotEmpty() && budget-- > 0) {
                val node = queue.removeFirst()
                if (node.isVisibleToUser) {
                    if (node.isEditable || node.className?.toString()?.endsWith("EditText") == true) {
                        editor = true
                        break
                    }
                    if (!node.isPassword) {
                        node.text?.toString()?.takeIf { it.length in 1..100 }?.let(texts::add)
                        node.contentDescription?.toString()?.takeIf { it.length in 1..100 }?.let(texts::add)
                    }
                }
                for (i in 0 until minOf(node.childCount, budget - queue.size)) {
                    node.getChild(i)?.let { queue.addLast(it) }
                }
            }
            val cls = if (event?.windowId == root.windowId) event.className else root.className
            val result = CallTitleParser.analyzeZaloScreen(root.packageName.toString(), cls.toString(),
                texts, comm, editor)
            if (result.isActiveCall || result.isRingingOnly || result.isEndedSignal && !result.chatScreen)
                return result
            if (best == null || result.chatScreen) best = result
        }
        return best
    }

    companion object {
        private const val CONTENT_THROTTLE_MS = 350L
        private const val CONNECT_SETTLE_DELAY_MS = 900L
        private const val MAX_NODES = 120

        @Volatile
        var isServiceConnected: Boolean = false
            private set

        private var activeInstanceRef: WeakReference<ZaloCallAccessibilityService>? = null

        fun retryWithAccessibility() {
            activeInstanceRef?.get()?.let {
                DiagnosticLog.event(LogEvent.fallbackA11yStart)
                it.inspect(Sample.event)
            }
        }

        fun onManualStopRequested() {
            activeInstanceRef?.get()?.handleManualStopRequested()
        }

        fun disableForBanking() {
            activeInstanceRef?.get()?.performDisableForBanking()
        }
    }
}

/** Main-thread window ownership. Late ticks cannot recreate a stopped or interrupted badge. */
internal class RecordingOverlay<T : Any>(private val detach: (T) -> Unit) {
    private var active = false
    private var view: T? = null
    val attached get() = view != null

    fun start() { active = true }

    fun show(refresh: Boolean, attach: (Int) -> T): T? {
        if (!active) return null
        if (refresh) remove()
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        return view ?: attach(flags).also { view = it }
    }

    private fun remove() {
        val current = view ?: return
        view = null
        detach(current)
    }

    fun stop() {
        active = false
        remove()
    }
}
