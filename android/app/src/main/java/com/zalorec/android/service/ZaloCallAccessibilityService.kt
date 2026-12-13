package com.zalorec.android.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.zalorec.android.data.AppSettings
import com.zalorec.android.model.CallType
import com.zalorec.android.util.CallTitleParser

/**
 * AccessibilityService watching `com.zing.zalo` / `vn.com.vng.zavi` call windows
 * (including interactive PiP/floating windows) to start/stop recording automatically
 * for Voice, Video, and Group Video calls. Never logs or stores chat messages.
 */
class ZaloCallAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var lastInspectMs: Long = 0L
    private var cachedCallerName: String = ""
    private var cachedCallType: CallType = CallType.VOICE
    private var lastPositiveEvidenceMs: Long = 0L

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!RecordingSessionController.isAutomaticNow()) return
            val inComm = isInCommunicationMode()
            val now = System.currentTimeMillis()
            if (inComm) {
                lastPositiveEvidenceMs = now
            }

            val elapsedSinceEvidence = now - lastPositiveEvidenceMs
            // Keep recording alive through screen-off (proximity sensor) and PiP while in call;
            // stop after 4 seconds without call UI AND without VoIP communication mode.
            if (!inComm && elapsedSinceEvidence >= CALL_END_GRACE_MS) {
                stopAutoRecording()
                return
            }
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isServiceConnected = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val evt = event ?: return
        val evtPkg = evt.packageName?.toString().orEmpty()
        val settings = AppSettings(this)

        // Allow Zalo events always; also allow window state checks while already auto-recording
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
        if (collected.texts.isEmpty()) return

        val pkg = collected.packageName.ifEmpty { evtPkg }
        val className = evt.className?.toString().orEmpty()
        val detection = CallTitleParser.analyzeZaloScreen(
            packageName = pkg,
            className = className,
            visibleTexts = collected.texts,
            isInCommunicationMode = isInCommunicationMode()
        )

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
            cachedCallerName = ""
            if (RecordingSessionController.isAutomaticNow()) {
                stopAutoRecording()
            }
            return
        }

        if (detection.isActiveCall) {
            lastPositiveEvidenceMs = now
            if (!RecordingSessionController.isRecordingNow() && settings.autoRecordZalo) {
                val caller = cachedCallerName.ifBlank { detection.callerName }.ifBlank { "Cuộc gọi Zalo" }
                val type = if (detection.callType.isVideo) detection.callType else cachedCallType
                startAutoRecording(caller, type)
            } else if (RecordingSessionController.isAutomaticNow()) {
                RecordingSessionController.updateLiveCallInfo(
                    cachedCallerName.ifBlank { detection.callerName },
                    detection.callType
                )
            }
        }
    }

    override fun onInterrupt() {
        handler.removeCallbacks(watchdogRunnable)
    }

    override fun onDestroy() {
        isServiceConnected = false
        handler.removeCallbacks(watchdogRunnable)
        super.onDestroy()
    }

    private fun startAutoRecording(callerName: String, callType: CallType) {
        lastPositiveEvidenceMs = System.currentTimeMillis()
        handler.removeCallbacks(watchdogRunnable)
        handler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)

        // On Android 14+ (API 34+), AccessibilityService running directly in-process avoids
        // background startForegroundService(MICROPHONE) SecurityException / FGS timeout crashes.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val res = RecordingSessionController.startRecording(this, true, callerName, callType)
            if (res.isSuccess) {
                CallRecordingService.resetNotificationRateLimit()
                CallRecordingService.cancelNotification(this, CallRecordingService.NOTIF_ID_PROMPT)
                CallRecordingService.attachTickNotificationUpdater(this)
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
            } else {
                CallRecordingService.postOneTapPromptNotification(this, callerName, callType)
            }
            return
        }

        try {
            CallRecordingService.startRecordingService(
                context = this,
                automatic = true,
                callerName = callerName,
                callType = callType
            )
        } catch (_: Exception) {
            val res = RecordingSessionController.startRecording(this, true, callerName, callType)
            if (res.isSuccess) {
                CallRecordingService.resetNotificationRateLimit()
                CallRecordingService.attachTickNotificationUpdater(this)
            } else {
                CallRecordingService.postOneTapPromptNotification(this, callerName, callType)
            }
        }
    }

    private fun stopAutoRecording() {
        handler.removeCallbacks(watchdogRunnable)
        cachedCallerName = ""
        cachedCallType = CallType.VOICE
        CallRecordingService.stopEverything(this)
    }

    private fun isInCommunicationMode(): Boolean {
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.mode == AudioManager.MODE_IN_COMMUNICATION || am.mode == AudioManager.MODE_IN_CALL
        } catch (_: Exception) {
            false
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

        // Also inspect interactive floating / PiP Zalo windows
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
        private const val WATCHDOG_INTERVAL_MS = 1500L
        private const val CALL_END_GRACE_MS = 4000L
        private const val MAX_NODES = 120

        @Volatile
        var isServiceConnected: Boolean = false
            private set
    }
}
