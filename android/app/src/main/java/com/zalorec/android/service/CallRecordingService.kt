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
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.zalorec.android.R
import com.zalorec.android.model.CallType
import com.zalorec.android.ui.MainActivity
import com.zalorec.android.util.CallTitleParser

/**
 * Foreground Service (`microphone`) handling reliable call recording notifications,
 * partial wake lock, and Android 14+ background-start safety.
 */
class CallRecordingService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val automatic = intent.getBooleanExtra(EXTRA_AUTOMATIC, false)
                val caller = intent.getStringExtra(EXTRA_CALLER).orEmpty()
                val callType = CallType.fromWire(intent.getStringExtra(EXTRA_CALL_TYPE))
                handleStart(automatic, caller, callType)
            }
            ACTION_BOOKMARK -> addBookmarkNow(this)
            ACTION_STOP -> stopEverything(this)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        RecordingSessionController.setOnTickCallback(null)
        if (RecordingSessionController.isRecordingNow()) {
            RecordingSessionController.stopAndSave()
        }
        cancelNotification(this, NOTIF_ID_RECORDING)
        resetNotificationRateLimit()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun handleStart(automatic: Boolean, caller: String, callType: CallType) {
        val displayCaller = caller.ifBlank { if (automatic) "Cuộc gọi Zalo" else "Ghi âm trực tiếp" }
        val initialNotif = buildOngoingNotification(this, displayCaller, callType, 0L, 0)

        var foregroundPromoted = false
        try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ID_RECORDING, initialNotif, fgsType)
            foregroundPromoted = true
        } catch (_: SecurityException) {
            foregroundPromoted = false
        } catch (_: Exception) {
            foregroundPromoted = false
        }

        // Critical Android 14+ guard: never leave a service started via startForegroundService
        // running without startForeground(), otherwise OS throws ForegroundServiceDidNotStartInTimeException.
        if (!foregroundPromoted) {
            stopSelf()
            val directRes = RecordingSessionController.startRecording(this, automatic, displayCaller, callType)
            if (directRes.isSuccess) {
                resetNotificationRateLimit()
                cancelNotification(this, NOTIF_ID_PROMPT)
                attachTickNotificationUpdater(applicationContext)
                postOrUpdateOngoingNotification(
                    applicationContext,
                    RecordingUiState(
                        isRecording = true,
                        isAutomatic = automatic,
                        callerName = displayCaller,
                        callType = callType
                    ),
                    force = true
                )
            } else if (automatic) {
                postOneTapPromptNotification(applicationContext, displayCaller, callType)
            }
            return
        }

        val result = RecordingSessionController.startRecording(this, automatic, displayCaller, callType)
        if (result.isFailure) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            if (automatic) {
                postOneTapPromptNotification(applicationContext, displayCaller, callType)
            }
            return
        }

        resetNotificationRateLimit()
        cancelNotification(this, NOTIF_ID_PROMPT)
        acquireWakeLock()
        attachTickNotificationUpdater(applicationContext)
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
        const val ACTION_START = "com.zalorec.android.action.START"
        const val ACTION_STOP = "com.zalorec.android.action.STOP"
        const val ACTION_BOOKMARK = "com.zalorec.android.action.BOOKMARK"

        const val EXTRA_AUTOMATIC = "extra_automatic"
        const val EXTRA_CALLER = "extra_caller"
        const val EXTRA_CALL_TYPE = "extra_call_type"

        const val CHANNEL_RECORDING = "zalorec_recording"
        const val CHANNEL_PROMPT = "zalorec_prompt"
        const val NOTIF_ID_RECORDING = 1001
        const val NOTIF_ID_PROMPT = 1002

        @Volatile
        private var lastNotifiedSec: Long = -1L

        fun resetNotificationRateLimit() {
            lastNotifiedSec = -1L
        }

        fun ensureNotificationChannels(context: Context) {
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
                        NotificationManager.IMPORTANCE_HIGH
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopEverything(context: Context) {
            val appCtx = context.applicationContext
            RecordingSessionController.setOnTickCallback(null)
            RecordingSessionController.stopAndSave()
            resetNotificationRateLimit()
            cancelNotification(appCtx, NOTIF_ID_RECORDING)
            runCatching { appCtx.stopService(Intent(appCtx, CallRecordingService::class.java)) }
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

        /**
         * High-priority 1-tap notification fallback used if Android 14+ blocks background
         * automatic microphone capture. Tapping it launches a Foreground Service with OS exemption.
         */
        fun postOneTapPromptNotification(
            context: Context,
            callerName: String,
            callType: CallType
        ) {
            ensureNotificationChannels(context)
            val startIntent = Intent(context, CallRecordingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_AUTOMATIC, true)
                putExtra(EXTRA_CALLER, callerName)
                putExtra(EXTRA_CALL_TYPE, callType.wireValue)
            }
            val pendingStart = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(
                    context,
                    20,
                    startIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            } else {
                PendingIntent.getService(
                    context,
                    20,
                    startIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }

            val notif = NotificationCompat.Builder(context, CHANNEL_PROMPT)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("Phát hiện cuộc gọi Zalo: $callerName")
                .setContentText("Chạm vào đây để BẮT ĐẦU GHI ÂM ngay")
                .setContentIntent(pendingStart)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .addAction(R.drawable.ic_mic, "Ghi âm ngay", pendingStart)
                .build()

            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID_PROMPT, notif)
        }
    }
}
