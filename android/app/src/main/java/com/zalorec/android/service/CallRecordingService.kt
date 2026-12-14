package com.zalorec.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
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
import com.zalorec.android.util.CallTitleParser

/**
 * Foreground Service (`microphone`) powering BOTH:
 * 1) Automatic Zalo VoIP standby detection via AudioManager.MODE_IN_COMMUNICATION (no AccessibilityService needed), and
 * 2) Direct 1-tap manual recording with rich notification actions.
 */
class CallRecordingService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var standbyEnabled: Boolean = false
    private var commModeEndedSinceMs: Long = 0L
    private var manualStoppedInCurrentCall: Boolean = false
    private var modeListener: AudioManager.OnModeChangedListener? = null

    private val standbyPoller = object : Runnable {
        override fun run() {
            if (!standbyEnabled) return
            evaluateCommunicationMode()
            val delay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 2000L else 1200L
            mainHandler.postDelayed(this, delay)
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
        stopAudioModeMonitor()
        RecordingSessionController.setOnTickCallback(null)
        RecordingSessionController.setStandbyActive(false)
        if (RecordingSessionController.isRecordingNow()) {
            RecordingSessionController.stopAndSave()
        }
        cancelNotification(this, NOTIF_ID_RECORDING)
        resetNotificationRateLimit()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun handleStartStandby() {
        standbyEnabled = true
        RecordingSessionController.setStandbyActive(true)
        if (!promoteToForeground(buildStandbyNotification(this))) {
            standbyEnabled = false
            RecordingSessionController.setStandbyActive(false)
            stopSelf()
            return
        }
        startAudioModeMonitor()
    }

    private fun handleStopStandby() {
        standbyEnabled = false
        RecordingSessionController.setStandbyActive(false)
        stopAudioModeMonitor()
        if (RecordingSessionController.isRecordingNow()) {
            // Let active manual recording finish; stopping will cleanly stop service later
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
        RecordingSessionController.setOnTickCallback(null)
        val savedItem = RecordingSessionController.stopAndSave()
        resetNotificationRateLimit()
        releaseWakeLock()

        if (savedItem != null && standbyEnabled) {
            postRecordingSavedNotification(this, savedItem)
        }

        if (standbyEnabled && AppSettings(this).autoRecordZalo) {
            RecordingSessionController.setStandbyActive(true)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID_RECORDING, buildStandbyNotification(this))
        } else {
            standbyEnabled = false
            RecordingSessionController.setStandbyActive(false)
            stopAudioModeMonitor()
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

    private fun startAudioModeMonitor() {
        stopAudioModeMonitor()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val listener = AudioManager.OnModeChangedListener { mode ->
                    mainHandler.post { handleModeTransition(mode) }
                }
                am.addOnModeChangedListener(mainExecutor, listener)
                modeListener = listener
            } catch (_: Exception) {
            }
        }
        mainHandler.post(standbyPoller)
    }

    private fun stopAudioModeMonitor() {
        mainHandler.removeCallbacks(standbyPoller)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            modeListener?.let { listener ->
                runCatching {
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    am.removeOnModeChangedListener(listener)
                }
            }
            modeListener = null
        }
    }

    private fun evaluateCommunicationMode() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        handleModeTransition(am.mode)
    }

    private fun handleModeTransition(mode: Int) {
        if (!standbyEnabled) return
        val settings = AppSettings(this)
        val inVoipComm = (mode == AudioManager.MODE_IN_COMMUNICATION)

        if (inVoipComm) {
            commModeEndedSinceMs = 0L
            if (!manualStoppedInCurrentCall && settings.autoRecordZalo && !RecordingSessionController.isRecordingNow()) {
                handleStartRecording(
                    automatic = true,
                    caller = "Cuộc gọi Zalo",
                    callType = CallType.VOICE
                )
            }
        } else {
            manualStoppedInCurrentCall = false
            if (RecordingSessionController.isAutomaticNow()) {
                val now = System.currentTimeMillis()
                if (commModeEndedSinceMs == 0L) {
                    commModeEndedSinceMs = now
                } else if (now - commModeEndedSinceMs >= CALL_END_GRACE_MS) {
                    commModeEndedSinceMs = 0L
                    handleStopRecording()
                }
            }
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

        private const val CALL_END_GRACE_MS = 3500L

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
            val intent = Intent(appCtx, CallRecordingService::class.java).apply {
                action = ACTION_STOP
            }
            val dispatched = runCatching { appCtx.startService(intent) }.isSuccess
            if (!dispatched && RecordingSessionController.isRecordingNow()) {
                RecordingSessionController.setOnTickCallback(null)
                RecordingSessionController.stopAndSave()
                resetNotificationRateLimit()
                cancelNotification(appCtx, NOTIF_ID_RECORDING)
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
