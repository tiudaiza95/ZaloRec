package com.zalorec.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.zalorec.android.R
import com.zalorec.android.data.AppSettings
import com.zalorec.android.model.CallType
import com.zalorec.android.model.RecordingItem
import com.zalorec.android.ui.MainActivity
import com.zalorec.android.util.CallLifecyclePolicy
import com.zalorec.android.util.CallSignals
import com.zalorec.android.util.BlockedAction
import android.os.PowerManager
import java.lang.ref.WeakReference
import com.zalorec.android.util.CallTitleParser
import com.zalorec.android.util.OngoingDecision
import com.zalorec.android.util.PermissionHelper
import com.zalorec.android.util.PauseSync

/**
 * Foreground Service (`microphone`) handling:
 * 1) Direct 1-tap manual recording and notification controls, and
 * 2) Optional Standby VoIP auto-detector (using `AudioPlaybackCallback` + `AudioRecordingCallback`
 *    + `CallLifecyclePolicy`, so it NEVER locks onto stuck `MODE_IN_COMMUNICATION`) when
 *    AccessibilityService is not active.
 */
class CallRecordingService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ownsRecording get() = RecordingSessionController.ownedByService()
    private var candidateSince: Long? = null
    private var promotionBlocked = false
    private var standbyEnabled: Boolean = false
    private var evidenceLostSinceMs: Long = 0L

    private val standbyPoller = object : Runnable {
        override fun run() {
            if (!standbyEnabled) return
            evaluateStandbyAudioState()
            if (standbyEnabled) mainHandler.postDelayed(this, CallLifecyclePolicy.WATCHDOG_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeService = WeakReference(this)
        DiagnosticLog.init(filesDir)
        isServiceRunning = true
        ensureNotificationChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A queued start (including a notification PendingIntent) can outlive Pause.
        if (AppSettings(this).bankSafePaused) {
            shutdownForBanking(this)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_START_STANDBY -> handleStartStandby()
            ACTION_STOP_STANDBY -> handleStopStandby()
            ACTION_START -> {
                val automatic = intent.getBooleanExtra(EXTRA_AUTOMATIC, false)
                val caller = intent.getStringExtra(EXTRA_CALLER).orEmpty()
                val callType = CallType.fromWire(intent.getStringExtra(EXTRA_CALL_TYPE))
                handleStartRecording(automatic, caller, callType)
            }
            ACTION_STOP -> if (ownsRecording) handleStopRecording() else if (!standbyEnabled) stopSelf()
        }
        PauseSync.changed(this)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (activeService?.get() === this) activeService = null
        isServiceRunning = false
        stopAudioCallbacks()
        if (ownsRecording && RecordingSessionController.isRecordingNow()) {
            RecordingSessionController.setOnTickCallback(null)
            DiagnosticLog.stop(StopReason.destroyed)
            RecordingSessionController.stopAndSave()?.let { postRecordingSavedNotification(this, it) }
        }
        RecordingSessionController.setStandbyActive(false)
        if (!RecordingSessionController.isRecordingNow()) {
            cancelNotification(this, NOTIF_ID_RECORDING)
            resetNotificationRateLimit()
            RecordingSessionController.releaseWakeLockSafely()
        }
        PauseSync.changed(this)
        super.onDestroy()
    }

    private fun handleStartStandby() {
        if (ownsRecording) return
        val settings = AppSettings(this)
        if (PauseSync.awaitingDisconnect || !CallLifecyclePolicy.shouldRunStandby(
                hasMic = PermissionHelper.hasMicPermission(this),
                autoRecord = settings.autoRecordZalo,
                accessibilityConnected = ZaloCallAccessibilityService.isServiceConnected,
                bankSafePaused = settings.bankSafePaused
            )
        ) {
            handleStopStandby()
            return
        }
        promotionBlocked = false
        standbyEnabled = true
        RecordingSessionController.setStandbyActive(true)
        if (!promoteToForeground(buildStandbyNotification(this), forMicrophoneRecording = false)) {
            standbyEnabled = false
            RecordingSessionController.setStandbyActive(false)
            stopSelf()
            return
        }
        startAudioCallbacks()
    }

    private fun handleStopStandby() {
        standbyEnabled = false
        RecordingSessionController.setStandbyActive(false)
        if (ownsRecording && RecordingSessionController.isAutomaticNow()) {
            DiagnosticLog.stop(StopReason.disabled)
            handleStopRecording()
            return
        }
        stopAudioCallbacks()
        if (ownsRecording) return
        if (!RecordingSessionController.isRecordingNow()) cancelNotification(this, NOTIF_ID_RECORDING)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun handleStartRecording(automatic: Boolean, caller: String, callType: CallType) {
        val prefs = AppSettings(this)
        if (!CallLifecyclePolicy.canStartRecording(automatic, prefs.autoRecordZalo, prefs.bankSafePaused)) {
            handleStopStandby()
            return
        }
        if (RecordingSessionController.isRecordingNow()) {
            if (!ownsRecording) handleStopStandby()
            return
        }
        if (!PermissionHelper.hasMicPermission(this)) {
            RecordingSessionController.postErrorNotice("Hãy cấp quyền micro để ghi âm.")
            handleStopStandby()
            return
        }
        val displayCaller = caller.ifBlank { if (automatic) "Cuộc gọi Zalo" else "Ghi âm trực tiếp" }
        val initialNotif = buildOngoingNotification(this, displayCaller, callType, 0L)

        if (!promoteToForeground(initialNotif, forMicrophoneRecording = true)) {
            promotionBlocked = true
            onPromotionBlocked(this, automatic)
            if (!standbyEnabled) stopSelf()
            return
        }

        val result = RecordingSessionController.startRecording(this, automatic, displayCaller, callType)
        if (result.isFailure) {
            promotionBlocked = true
            val settings = AppSettings(this)
            if (standbyEnabled && CallLifecyclePolicy.shouldRunStandby(
                    hasMic = PermissionHelper.hasMicPermission(this),
                    autoRecord = settings.autoRecordZalo,
                    accessibilityConnected = ZaloCallAccessibilityService.isServiceConnected,
                    bankSafePaused = settings.bankSafePaused
                )
            ) {
                if (!promoteToForeground(buildStandbyNotification(this), false)) handleStopStandby()
            } else {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return
        }

        cancelNotification(this, NOTIF_ID_START)
        evidenceLostSinceMs = 0L
        candidateSince = null
        resetNotificationRateLimit()
        RecordingSessionController.setOnTickCallback { state ->
            if (state.isRecording) postOrUpdateOngoingNotification(applicationContext, state)
            else handleStopRecording()
        }
    }

    private fun handleStopRecording() {
        candidateSince = null
        RecordingSessionController.setOnTickCallback(null)
        val savedItem = RecordingSessionController.stopAndSave()
        resetNotificationRateLimit()
        RecordingSessionController.releaseWakeLockSafely()

        if (savedItem != null) {
            postRecordingSavedNotification(this, savedItem)
        }

        val settings = AppSettings(this)
        if (standbyEnabled && CallLifecyclePolicy.shouldRunStandby(
                hasMic = PermissionHelper.hasMicPermission(this),
                autoRecord = settings.autoRecordZalo,
                accessibilityConnected = ZaloCallAccessibilityService.isServiceConnected,
                bankSafePaused = settings.bankSafePaused
            )
        ) {
            RecordingSessionController.setStandbyActive(true)
            val standbyNotif = buildStandbyNotification(this)
            if (!promoteToForeground(standbyNotif, forMicrophoneRecording = false)) {
                handleStopStandby()
            }
        } else {
            standbyEnabled = false
            RecordingSessionController.setStandbyActive(false)
            stopAudioCallbacks()
            cancelNotification(this, NOTIF_ID_RECORDING)
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun promoteToForeground(notification: Notification, forMicrophoneRecording: Boolean): Boolean {
        return try {
            val fgsType = resolveForegroundServiceType(Build.VERSION.SDK_INT, forMicrophoneRecording)
            ServiceCompat.startForeground(this, NOTIF_ID_RECORDING, notification, fgsType)
            true
        } catch (e: SecurityException) {
            DiagnosticLog.event(LogEvent.promotionBlockedSecurity)
            RecordingSessionController.postErrorNotice(
                "Thiếu quyền ghi âm hoặc Android chặn chạy nền. Hãy mở ZaloRec hoặc bật Trợ năng ZaloRec."
            )
            false
        } catch (e: IllegalStateException) {
            DiagnosticLog.event(LogEvent.promotionBlockedBackground)
            val msg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is android.app.ForegroundServiceStartNotAllowedException
            ) {
                "Android 14+ đang chặn chạy nền tự động. Hãy mở ZaloRec hoặc bật Trợ năng ZaloRec."
            } else {
                "Không thể khởi động dịch vụ nền lúc này. Hãy mở ZaloRec để tiếp tục."
            }
            RecordingSessionController.postErrorNotice(msg)
            false
        } catch (_: Exception) {
            DiagnosticLog.event(LogEvent.promotionBlockedOther)
            RecordingSessionController.postErrorNotice("Không thể chạy dịch vụ ghi âm. Hãy thử lại trong ứng dụng.")
            false
        }
    }

    private fun startAudioCallbacks() {
        mainHandler.removeCallbacks(standbyPoller)
        VoipAudioMonitor.attach(this, VoipAudioMonitor.MonitorOwner.STANDBY_FALLBACK) {
            evaluateStandbyAudioState()
        }
        mainHandler.post(standbyPoller)
    }

    private fun stopAudioCallbacks() {
        candidateSince = null
        cancelNotification(this, NOTIF_ID_START)
        mainHandler.removeCallbacks(standbyPoller)
        VoipAudioMonitor.detach(this, VoipAudioMonitor.MonitorOwner.STANDBY_FALLBACK)
    }

    private fun evaluateStandbyAudioState() {
        if (!standbyEnabled) return
        if (AppSettings(this).bankSafePaused) {
            shutdownForBanking(this)
            return
        }
        // Finish supervising an existing service recording during a handoff.
        // Accessibility alone may start a new one while connected.
        if (!PermissionHelper.hasMicPermission(this)) {
            standbyEnabled = false
            if (ownsRecording) {
                DiagnosticLog.stop(StopReason.permission)
                handleStopRecording()
            } else handleStopStandby()
            return
        }
        if (ZaloCallAccessibilityService.isServiceConnected) {
            // The accessibility watchdog now observes both UI and audio, including
            // a session originally started by standby. Keep its FGS until stop.
            if (!ownsRecording) handleStopStandby()
            return
        }
        val snap = VoipAudioMonitor.refreshSnapshot(this)
        val signals = CallSignals(
            hasActiveCallUi = false,
            hasEndedUiSignal = false,
            isRingingOnlyUi = false,
            hasVoipPlayback = snap.hasVoipPlayback,
            hasExternalVoipMic = snap.hasExternalVoipMic,
            inCommMode = snap.inCommMode
        )

        val settings = AppSettings(this)
        DiagnosticLog.detection(Sample.standby, false, false, CallType.VOICE, signals,
            RecordingSessionController.isManualStoppedInCurrentCall(),
            getSystemService(PowerManager::class.java).isInteractive)
        if (ownsRecording && RecordingSessionController.isAutomaticNow()) {
            RecordingSessionController.updateCallEvidence(signals)
            val now = android.os.SystemClock.elapsedRealtime()
            if (signals.hasRealCallEvidence) {
                evidenceLostSinceMs = 0L
            } else if (evidenceLostSinceMs == 0L) {
                evidenceLostSinceMs = now
            }
            val lostMs = if (evidenceLostSinceMs == 0L) 0L else (now - evidenceLostSinceMs)
            if (CallLifecyclePolicy.evaluateOngoingCall(signals, lostMs) != OngoingDecision.KEEP_RECORDING) {
                evidenceLostSinceMs = 0L
                DiagnosticLog.stop(StopReason.grace)
                handleStopRecording()
            }
        } else {
            RecordingSessionController.syncManualStopWithCallSignals(signals)
            if (!signals.hasRealCallEvidence && promotionBlocked) {
                promotionBlocked = false
                cancelNotification(this, NOTIF_ID_START)
            }
            // A ringtone or a stuck playback track alone must not open the mic.
            if (promotionBlocked || !settings.autoRecordZalo || RecordingSessionController.isRecordingNow() ||
                !signals.hasExternalVoipMic || !(signals.hasVoipPlayback || signals.inCommMode) ||
                RecordingSessionController.isManualStoppedInCurrentCall()) {
                candidateSince = null
                return
            }
            val now = android.os.SystemClock.elapsedRealtime()
            val since = candidateSince
            if (since == null) {
                candidateSince = now
                DiagnosticLog.event(LogEvent.scheduleStart)
            } else if (now - since >= CallLifecyclePolicy.WATCHDOG_MS) {
                candidateSince = null
                handleStartRecording(true, "Cuộc gọi Zalo", CallType.VOICE)
            }
        }
    }

    companion object {
        const val ACTION_START_STANDBY = "com.zalorec.android.action.START_STANDBY"
        const val ACTION_STOP_STANDBY = "com.zalorec.android.action.STOP_STANDBY"
        const val ACTION_START = "com.zalorec.android.action.START"
        const val ACTION_STOP = "com.zalorec.android.action.STOP"
        const val ACTION_START_MANUAL = "com.zalorec.android.action.START_MANUAL"

        const val EXTRA_AUTOMATIC = "extra_automatic"
        const val EXTRA_CALLER = "extra_caller"
        const val EXTRA_CALL_TYPE = "extra_call_type"

        const val CHANNEL_RECORDING = "zalorec_recording"
        const val CHANNEL_PROMPT = "zalorec_prompt"
        const val NOTIF_ID_RECORDING = 1001
        const val NOTIF_ID_SAVED = 1002
        private const val NOTIF_ID_START = 1003
        private const val CHANNEL_START = "zalorec_start"
        private var activeService: WeakReference<CallRecordingService>? = null

        // Stop the existing instance directly. Sending another startService(STOP)
        // can fail in the background or race a foreground-service start in flight.
        fun shutdownForBanking(context: Context) {
            activeService?.get()?.let { service ->
                service.standbyEnabled = false
                service.stopAudioCallbacks()
                runCatching { ServiceCompat.stopForeground(service, ServiceCompat.STOP_FOREGROUND_REMOVE) }
                service.stopSelf()
            }
            runCatching { context.stopService(Intent(context, CallRecordingService::class.java)) }
            RecordingSessionController.setStandbyActive(false)
            resetNotificationRateLimit()
            clearRecorderNotifications(context)
        }

        fun clearRecorderNotifications(context: Context) {
            cancelNotification(context, NOTIF_ID_START)
            cancelNotification(context, NOTIF_ID_RECORDING)
            cancelNotification(context, NOTIF_ID_SAVED)
        }

        fun hasRecorderNotifications(context: Context): Boolean = runCatching {
            context.getSystemService(NotificationManager::class.java).activeNotifications.any {
                it.id == NOTIF_ID_START || it.id == NOTIF_ID_RECORDING || it.id == NOTIF_ID_SAVED
            }
        }.getOrDefault(true)

        // All service, receiver and accessibility callbacks run on the main looper.
        fun finishOwnedRecording(): Boolean {
            val service = activeService?.get() ?: return false
            if (!service.ownsRecording) return false
            service.handleStopRecording()
            return true
        }

        private fun onPromotionBlocked(context: Context, automatic: Boolean) {
            when (CallLifecyclePolicy.blockedAction(automatic, ZaloCallAccessibilityService.isServiceConnected)) {
                BlockedAction.ACCESSIBILITY -> ZaloCallAccessibilityService.retryWithAccessibility()
                BlockedAction.SHOW_ERROR -> Unit
                BlockedAction.PROMPT -> {
                    if (!PermissionHelper.hasNotificationPermission(context)) return
                    ensureNotificationChannels(context)
                    val start = Intent(context, CallRecordingService::class.java).apply {
                        action = ACTION_START
                        putExtra(EXTRA_AUTOMATIC, false)
                        putExtra(EXTRA_CALL_TYPE, CallType.MANUAL.wireValue)
                    }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    val tap = if (Build.VERSION.SDK_INT >= 26)
                        PendingIntent.getForegroundService(context, 15, start, flags)
                    else PendingIntent.getService(context, 15, start, flags)
                    val action = "Chạm để bắt đầu ghi ngay"
                    val notification = NotificationCompat.Builder(context, CHANNEL_START)
                        .setSmallIcon(R.drawable.ic_mic)
                        .setContentTitle("Android đã chặn tự ghi từ nền")
                        .setContentText(action)
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setContentIntent(tap)
                        .addAction(R.drawable.ic_mic, action, tap)
                        .setAutoCancel(true)
                        .build()
                    runCatching { context.getSystemService(NotificationManager::class.java)
                        .notify(NOTIF_ID_START, notification) }
                }
            }
        }

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        @Volatile
        private var lastNotifiedSec: Long = -1L

        internal fun resolveForegroundServiceType(sdkInt: Int, forMicrophoneRecording: Boolean): Int {
            return if (forMicrophoneRecording) {
                if (sdkInt >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                }
            } else {
                if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                }
            }
        }

        fun resetNotificationRateLimit() {
            lastNotifiedSec = -1L
        }

        fun ensureNotificationChannels(context: Context) {
            try {
                createChannels(context)
            } catch (_: SecurityException) {
                // Permission can be revoked between checking settings and creating a channel.
            }
        }

        private fun createChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_RECORDING) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_RECORDING,
                        context.getString(R.string.notif_channel_rec_name),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = context.getString(R.string.notif_channel_rec_desc)
                        setShowBadge(false)
                    }
                )
            }
            if (nm.getNotificationChannel(CHANNEL_START) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL_START,
                    "Nhắc bắt đầu ghi âm", NotificationManager.IMPORTANCE_HIGH))
            }
            if (nm.getNotificationChannel(CHANNEL_PROMPT) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_PROMPT,
                        context.getString(R.string.notif_channel_prompt_name),
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        description = context.getString(R.string.notif_channel_prompt_desc)
                    }
                )
            }
        }

        fun postOrUpdateOngoingNotification(
            context: Context,
            state: RecordingUiState,
            force: Boolean = false
        ) {
            if (!state.isRecording || AppSettings(context).bankSafePaused ||
                !PermissionHelper.hasNotificationPermission(context)) return
            if (!force && state.elapsedSec == lastNotifiedSec) return
            lastNotifiedSec = state.elapsedSec
            ensureNotificationChannels(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notification = buildOngoingNotification(context, state.callerName, state.callType, state.elapsedSec)
            runCatching { nm.notify(NOTIF_ID_RECORDING, notification) }
        }

        fun buildStandbyNotification(context: Context): Notification {
            val openAppIntent = PendingIntent.getActivity(
                context,
                10,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val quickRecordIntent = PendingIntent.getBroadcast(
                context,
                13,
                Intent(context, RecordingActionReceiver::class.java).apply { action = ACTION_START_MANUAL },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val stopStandbyIntent = PendingIntent.getBroadcast(
                context,
                14,
                Intent(context, RecordingActionReceiver::class.java).apply { action = ACTION_STOP_STANDBY },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            return NotificationCompat.Builder(context, CHANNEL_RECORDING)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("ZaloRec đang trực ghi âm Zalo")
                .setContentText(if (Build.VERSION.SDK_INT >= 34) "Chưa bật Trợ năng • Có thể cần chạm để ghi" else "Đang theo dõi âm thanh cuộc gọi")
                .setContentIntent(openAppIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(R.drawable.ic_mic, "Ghi ngay", quickRecordIntent)
                .addAction(R.drawable.ic_stop, "Tắt trực", stopStandbyIntent)
                .build()
        }

        fun buildOngoingNotification(
            context: Context,
            caller: String,
            callType: CallType,
            elapsedSec: Long,
        ): Notification {
            val openAppIntent = PendingIntent.getActivity(
                context,
                10,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val stopIntent = PendingIntent.getBroadcast(
                context,
                11,
                Intent(context, RecordingActionReceiver::class.java).apply { action = ACTION_STOP },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val timerText = CallTitleParser.formatTimerHms(elapsedSec)
            val contentText = callType.labelVi + " • " + timerText

            return NotificationCompat.Builder(context, CHANNEL_RECORDING)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("Đang ghi âm: $caller")
                .setContentText(contentText)
                .setContentIntent(openAppIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(R.drawable.ic_stop, "Dừng & lưu", stopIntent)
                .build()
        }

        fun postRecordingSavedNotification(context: Context, item: RecordingItem) {
            if (AppSettings(context).bankSafePaused || !PermissionHelper.hasNotificationPermission(context)) return
            ensureNotificationChannels(context)
            val openAppIntent = PendingIntent.getActivity(
                context,
                21,
                Intent(context, MainActivity::class.java).apply {
                    putExtra(MainActivity.EXTRA_OPEN_TAB, "library")
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_PROMPT)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("Đã lưu bản ghi: ${item.callerName}")
                .setContentText("Thời lượng ${CallTitleParser.formatDuration(item.durationSec)} • Chạm để nghe lại")
                .setContentIntent(openAppIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching { nm.notify(NOTIF_ID_SAVED, notif) }
        }

        fun startStandby(context: Context) {
            if (PauseSync.awaitingDisconnect) return
            val settings = AppSettings(context)
            if (!CallLifecyclePolicy.shouldRunStandby(
                    hasMic = PermissionHelper.hasMicPermission(context),
                    autoRecord = settings.autoRecordZalo,
                    accessibilityConnected = ZaloCallAccessibilityService.isServiceConnected,
                    bankSafePaused = settings.bankSafePaused
                ) || RecordingSessionController.isRecordingNow()
            ) return
            val intent = Intent(context, CallRecordingService::class.java).apply {
                action = ACTION_START_STANDBY
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: SecurityException) {
                RecordingSessionController.setStandbyActive(false)
                RecordingSessionController.postErrorNotice(
                    "Chưa thể bật chế độ trực tự động. Hãy cấp quyền Micro hoặc bật Trợ năng ZaloRec."
                )
            } catch (e: IllegalStateException) {
                RecordingSessionController.setStandbyActive(false)
                RecordingSessionController.postErrorNotice(
                    "Android đang giới hạn bật dịch vụ trực từ nền. Hãy mở ứng dụng hoặc bật Trợ năng ZaloRec."
                )
            } catch (_: Exception) {
                RecordingSessionController.setStandbyActive(false)
                RecordingSessionController.postErrorNotice("Không thể bật chế độ trực ghi âm lúc này.")
            }
        }

        fun stopStandby(context: Context) {
            if (isServiceRunning &&
                (RecordingSessionController.isStandbyActiveNow() || !RecordingSessionController.isRecordingNow())
            ) {
                activeService?.get()?.handleStopStandby()
            } else if (!RecordingSessionController.isRecordingNow()) {
                RecordingSessionController.setStandbyActive(false)
                runCatching { context.stopService(Intent(context, CallRecordingService::class.java)) }
            }
        }

        fun startRecordingService(
            context: Context,
            automatic: Boolean,
            callerName: String,
            callType: CallType
        ) {
            val settings = AppSettings(context)
            if (RecordingSessionController.isRecordingNow() ||
                !CallLifecyclePolicy.canStartRecording(automatic, settings.autoRecordZalo, settings.bankSafePaused)) return
            if (!PermissionHelper.hasMicPermission(context)) {
                RecordingSessionController.postErrorNotice("Hãy cấp quyền micro để ghi âm.")
                return
            }
            val intent = Intent(context, CallRecordingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_AUTOMATIC, automatic)
                putExtra(EXTRA_CALLER, callerName)
                putExtra(EXTRA_CALL_TYPE, callType.wireValue)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: SecurityException) {
                DiagnosticLog.event(LogEvent.promotionBlockedSecurity)
                onPromotionBlocked(context, automatic)
                RecordingSessionController.postErrorNotice(
                    "Thiếu quyền ghi âm hoặc Android đang chặn chạy nền. Hãy mở ứng dụng ZaloRec."
                )
            } catch (e: IllegalStateException) {
                DiagnosticLog.event(LogEvent.promotionBlockedBackground)
                onPromotionBlocked(context, automatic)
                RecordingSessionController.postErrorNotice(
                    "Android đang chặn mở dịch vụ ghi âm từ nền. Hãy mở ứng dụng hoặc bật Trợ năng ZaloRec."
                )
            } catch (_: Exception) {
                RecordingSessionController.postErrorNotice("Không thể bắt đầu ghi âm lúc này.")
            }
        }

        fun triggerManualFromService(context: Context) {
            startRecordingService(
                context = context,
                automatic = false,
                callerName = "Ghi âm trực tiếp",
                callType = CallType.MANUAL
            )
        }

        fun stopActiveRecording(context: Context) {
            val appCtx = context.applicationContext
            if (!RecordingSessionController.isRecordingNow()) return
            DiagnosticLog.stop(StopReason.manual)
            RecordingSessionController.markManualStopIfAutomatic()
            ZaloCallAccessibilityService.onManualStopRequested()
            if (finishOwnedRecording()) return
            RecordingSessionController.setOnTickCallback(null)
            val saved = RecordingSessionController.stopAndSave()
            resetNotificationRateLimit()
            cancelNotification(appCtx, NOTIF_ID_RECORDING)
            if (saved != null && (ZaloCallAccessibilityService.isServiceConnected || RecordingSessionController.isStandbyActiveNow())) {
                postRecordingSavedNotification(appCtx, saved)
            }
        }

        fun cancelNotification(context: Context, id: Int) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching { nm.cancel(id) }
        }
    }
}
