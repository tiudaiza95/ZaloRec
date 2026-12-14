package com.zalorec.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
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
import com.zalorec.android.util.CallTitleParser
import com.zalorec.android.util.OngoingDecision

/**
 * Foreground Service (`microphone`) handling:
 * 1) Direct 1-tap manual recording and notification controls, and
 * 2) Optional Standby VoIP auto-detector (using `AudioPlaybackCallback` + `AudioRecordingCallback`
 *    + `CallLifecyclePolicy`, so it NEVER locks onto stuck `MODE_IN_COMMUNICATION`) when
 *    AccessibilityService is not active.
 */
class CallRecordingService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var standbyEnabled: Boolean = false
    private var evidenceLostSinceMs: Long = 0L
    private var manualStoppedInCurrentCall: Boolean = false
    private var hasVoipPlayback: Boolean = false
    private var hasExternalVoipMic: Boolean = false
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null

    private val standbyPoller = object : Runnable {
        override fun run() {
            if (!standbyEnabled) return
            evaluateStandbyAudioState()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_STANDBY -> handleStartStandby()
            ACTION_STOP_STANDBY -> handleStopStandby()
            ACTION_START -> {
                val automatic = intent.getBooleanExtra(EXTRA_AUTOMATIC, false)
                val caller = intent.getStringExtra(EXTRA_CALLER).orEmpty()
                val callType = CallType.fromWire(intent.getStringExtra(EXTRA_CALL_TYPE))
                handleStartRecording(automatic, caller, callType)
            }
            ACTION_BOOKMARK -> addBookmarkNow(this)
            ACTION_STOP -> {
                if (RecordingSessionController.isAutomaticNow()) {
                    manualStoppedInCurrentCall = true
                }
                handleStopRecording()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopAudioCallbacks()
        RecordingSessionController.setOnTickCallback(null)
        RecordingSessionController.setStandbyActive(false)
        if (RecordingSessionController.isRecordingNow()) {
            RecordingSessionController.stopAndSave()
        }
        ZaloCallAccessibilityService.hideActiveOverlay()
        cancelNotification(this, NOTIF_ID_RECORDING)
        resetNotificationRateLimit()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun handleStartStandby() {
        if (ZaloCallAccessibilityService.isServiceConnected) {
            handleStopStandby()
            return
        }
        standbyEnabled = true
        RecordingSessionController.setStandbyActive(true)
        if (!promoteToForeground(buildStandbyNotification(this))) {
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
        stopAudioCallbacks()
        if (RecordingSessionController.isRecordingNow()) {
            return
        }
        cancelNotification(this, NOTIF_ID_RECORDING)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun handleStartRecording(automatic: Boolean, caller: String, callType: CallType) {
        val displayCaller = caller.ifBlank { if (automatic) "Cuộc gọi Zalo" else "Ghi âm trực tiếp" }
        val initialNotif = buildOngoingNotification(this, displayCaller, callType, 0L, 0)

        if (!promoteToForeground(initialNotif)) {
            stopSelf()
            return
        }

        val result = RecordingSessionController.startRecording(this, automatic, displayCaller, callType)
        if (result.isFailure) {
            if (standbyEnabled && AppSettings(this).autoRecordZalo) {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID_RECORDING, buildStandbyNotification(this))
            } else {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return
        }

        resetNotificationRateLimit()
        acquireWakeLock()
        attachTickNotificationUpdater(applicationContext)
    }

    private fun handleStopRecording() {
        ZaloCallAccessibilityService.hideActiveOverlay()
        RecordingSessionController.setOnTickCallback(null)
        val savedItem = RecordingSessionController.stopAndSave()
        resetNotificationRateLimit()
        releaseWakeLock()

        if (savedItem != null && (standbyEnabled || ZaloCallAccessibilityService.isServiceConnected)) {
            postRecordingSavedNotification(this, savedItem)
        }

        if (standbyEnabled && AppSettings(this).autoRecordZalo && !ZaloCallAccessibilityService.isServiceConnected) {
            RecordingSessionController.setStandbyActive(true)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID_RECORDING, buildStandbyNotification(this))
        } else {
            standbyEnabled = false
            RecordingSessionController.setStandbyActive(false)
            stopAudioCallbacks()
            cancelNotification(this, NOTIF_ID_RECORDING)
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun promoteToForeground(notification: Notification): Boolean {
        return try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ID_RECORDING, notification, fgsType)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun startAudioCallbacks() {
        stopAudioCallbacks()
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val pbCb = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                    hasVoipPlayback = configs?.any {
                        it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
                    } == true
                    evaluateStandbyAudioState()
                }
            }
            playbackCallback = pbCb
            runCatching { am.registerAudioPlaybackCallback(pbCb, mainHandler) }
        }
        val recCb = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                hasExternalVoipMic = hasExternalVoiceComm(configs)
                evaluateStandbyAudioState()
            }
        }
        recordingCallback = recCb
        runCatching { am.registerAudioRecordingCallback(recCb, mainHandler) }
        mainHandler.post(standbyPoller)
    }

    private fun stopAudioCallbacks() {
        mainHandler.removeCallbacks(standbyPoller)
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            playbackCallback?.let { runCatching { am.unregisterAudioPlaybackCallback(it) } }
            playbackCallback = null
        }
        recordingCallback?.let { runCatching { am.unregisterAudioRecordingCallback(it) } }
        recordingCallback = null
    }

    private fun evaluateStandbyAudioState() {
        if (!standbyEnabled) return
        if (ZaloCallAccessibilityService.isServiceConnected) {
            handleStopStandby()
            return
        }
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            hasVoipPlayback = runCatching {
                am.activePlaybackConfigurations.any {
                    it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
                }
            }.getOrDefault(hasVoipPlayback)
        }
        hasExternalVoipMic = runCatching {
            hasExternalVoiceComm(am.activeRecordingConfigurations)
        }.getOrDefault(hasExternalVoipMic)

        val inComm = am.mode == AudioManager.MODE_IN_COMMUNICATION
        val signals = CallSignals(
            hasActiveCallUi = false,
            hasEndedUiSignal = false,
            isRingingOnlyUi = false,
            hasVoipPlayback = hasVoipPlayback,
            hasExternalVoipMic = hasExternalVoipMic,
            inCommMode = inComm
        )

        val settings = AppSettings(this)
        if (RecordingSessionController.isAutomaticNow()) {
            val now = System.currentTimeMillis()
            if (signals.hasRealCallEvidence) {
                evidenceLostSinceMs = 0L
            } else if (evidenceLostSinceMs == 0L) {
                evidenceLostSinceMs = now
            }
            val lostMs = if (evidenceLostSinceMs == 0L) 0L else (now - evidenceLostSinceMs)
            if (CallLifecyclePolicy.evaluateOngoingCall(signals, lostMs) != OngoingDecision.KEEP_RECORDING) {
                evidenceLostSinceMs = 0L
                handleStopRecording()
            }
        } else {
            if (!signals.hasRealCallEvidence && !inComm) {
                manualStoppedInCurrentCall = false
            }
            if (!manualStoppedInCurrentCall &&
                settings.autoRecordZalo &&
                !RecordingSessionController.isRecordingNow() &&
                CallLifecyclePolicy.shouldStartAutoRecord(signals)
            ) {
                evidenceLostSinceMs = 0L
                handleStartRecording(true, "Cuộc gọi Zalo", CallType.VOICE)
            }
        }
    }

    private fun hasExternalVoiceComm(configs: List<AudioRecordingConfiguration>?): Boolean {
        if (configs.isNullOrEmpty()) return false
        val ownSource = RecordingSessionController.activeCaptureSourceCode()
        return configs.any { cfg ->
            val src = cfg.clientAudioSource
            src == MediaRecorder.AudioSource.VOICE_COMMUNICATION && src != ownSource
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZaloRec::CallRecordingWakeLock")
            wakeLock?.acquire(4 * 60 * 60 * 1000L)
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        } finally {
            wakeLock = null
        }
    }

    companion object {
        const val ACTION_START_STANDBY = "com.zalorec.android.action.START_STANDBY"
        const val ACTION_STOP_STANDBY = "com.zalorec.android.action.STOP_STANDBY"
        const val ACTION_START = "com.zalorec.android.action.START"
        const val ACTION_STOP = "com.zalorec.android.action.STOP"
        const val ACTION_BOOKMARK = "com.zalorec.android.action.BOOKMARK"
        const val ACTION_START_MANUAL = "com.zalorec.android.action.START_MANUAL"

        const val EXTRA_AUTOMATIC = "extra_automatic"
        const val EXTRA_CALLER = "extra_caller"
        const val EXTRA_CALL_TYPE = "extra_call_type"

        const val CHANNEL_RECORDING = "zalorec_recording"
        const val CHANNEL_PROMPT = "zalorec_prompt"
        const val NOTIF_ID_RECORDING = 1001
        const val NOTIF_ID_SAVED = 1002

        @Volatile
        private var lastNotifiedSec: Long = -1L

        fun resetNotificationRateLimit() {
            lastNotifiedSec = -1L
        }

        fun ensureNotificationChannels(context: Context) {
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

        fun attachTickNotificationUpdater(context: Context) {
            val appCtx = context.applicationContext
            RecordingSessionController.setOnTickCallback { state ->
                postOrUpdateOngoingNotification(appCtx, state, force = false)
            }
        }

        fun postOrUpdateOngoingNotification(
            context: Context,
            state: RecordingUiState,
            force: Boolean = false
        ) {
            if (!state.isRecording) return
            if (!force && state.elapsedSec == lastNotifiedSec) return
            lastNotifiedSec = state.elapsedSec
            ensureNotificationChannels(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(
                NOTIF_ID_RECORDING,
                buildOngoingNotification(
                    context = context,
                    caller = state.callerName,
                    callType = state.callType,
                    elapsedSec = state.elapsedSec,
                    bookmarkCount = state.bookmarkCount
                )
            )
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
                .setContentText("Sẵn sàng • Tự ghi khi có cuộc gọi thoại hoặc video")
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
            bookmarkCount: Int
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

            val bookmarkIntent = PendingIntent.getBroadcast(
                context,
                12,
                Intent(context, RecordingActionReceiver::class.java).apply { action = ACTION_BOOKMARK },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val timerText = CallTitleParser.formatTimerHms(elapsedSec)
            val bookmarkSuffix = if (bookmarkCount > 0) " • 🚩 $bookmarkCount mốc" else ""
            val contentText = "${callType.labelVi} • $timerText$bookmarkSuffix"

            return NotificationCompat.Builder(context, CHANNEL_RECORDING)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("Đang ghi âm: $caller")
                .setContentText(contentText)
                .setContentIntent(openAppIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(R.drawable.ic_stop, "Dừng & lưu", stopIntent)
                .addAction(R.drawable.ic_flag, "Đánh dấu", bookmarkIntent)
                .build()
        }

        fun postRecordingSavedNotification(context: Context, item: RecordingItem) {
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
            nm.notify(NOTIF_ID_SAVED, notif)
        }

        fun startStandby(context: Context) {
            if (ZaloCallAccessibilityService.isServiceConnected) return
            val intent = Intent(context, CallRecordingService::class.java).apply {
                action = ACTION_START_STANDBY
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopStandby(context: Context) {
            val appCtx = context.applicationContext
            if (RecordingSessionController.isStandbyActiveNow() || !RecordingSessionController.isRecordingNow()) {
                val intent = Intent(appCtx, CallRecordingService::class.java).apply {
                    action = ACTION_STOP_STANDBY
                }
                runCatching { appCtx.startService(intent) }
            }
        }

        fun startRecordingService(
            context: Context,
            automatic: Boolean,
            callerName: String,
            callType: CallType
        ) {
            val intent = Intent(context, CallRecordingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_AUTOMATIC, automatic)
                putExtra(EXTRA_CALLER, callerName)
                putExtra(EXTRA_CALL_TYPE, callType.wireValue)
            }
            ContextCompat.startForegroundService(context, intent)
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
            ZaloCallAccessibilityService.hideActiveOverlay()
            val intent = Intent(appCtx, CallRecordingService::class.java).apply {
                action = ACTION_STOP
            }
            val dispatched = runCatching { appCtx.startService(intent) }.isSuccess
            if (!dispatched || ZaloCallAccessibilityService.isServiceConnected) {
                RecordingSessionController.setOnTickCallback(null)
                val saved = RecordingSessionController.stopAndSave()
                resetNotificationRateLimit()
                cancelNotification(appCtx, NOTIF_ID_RECORDING)
                if (saved != null && ZaloCallAccessibilityService.isServiceConnected) {
                    postRecordingSavedNotification(appCtx, saved)
                }
            }
        }

        fun addBookmarkNow(context: Context) {
            val appCtx = context.applicationContext
            RecordingSessionController.addLiveBookmark()
            val st = RecordingSessionController.state.value ?: return
            if (st.isRecording) {
                postOrUpdateOngoingNotification(appCtx, st, force = true)
            }
        }

        fun cancelNotification(context: Context, id: Int) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(id)
        }
    }
}
