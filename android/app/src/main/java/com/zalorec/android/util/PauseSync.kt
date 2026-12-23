package com.zalorec.android.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.zalorec.android.data.AppSettings
import com.zalorec.android.service.CallRecordingService
import com.zalorec.android.service.RecordingSessionController
import com.zalorec.android.service.VoipAudioMonitor
import com.zalorec.android.service.ZaloCallAccessibilityService
import com.zalorec.android.service.ZaloRecTileService
import com.zalorec.android.service.ZaloRecWidget

/** Main-looper broadcasts to visible screens and system surfaces. No periodic background work. */
object PauseSync {
    private val handler = Handler(Looper.getMainLooper())
    private val changes = MutableLiveData<Unit>()
    val updates: LiveData<Unit> = changes
    private var deadline = 0L
    private var recheck: Runnable? = null
    val waiting get() = SystemClock.elapsedRealtime() < deadline
    var pauseSaveFailed = false
        private set
    private var disconnectCheck: Runnable? = null
    val awaitingDisconnect get() = disconnectCheck != null

    fun beginShutdown(persisted: Boolean) {
        pauseSaveFailed = !persisted
        deadline = SystemClock.elapsedRealtime() + 4_000L
    }

    // The system can unbind us before it updates the secure setting. Never
    // restore standby in that gap. A fresh binding or a pause cancels the check.
    fun afterDisconnect(context: Context, restoreStandby: Boolean) {
        val app = context.applicationContext
        val end = SystemClock.elapsedRealtime() + 2_000L
        disconnectCheck?.let(handler::removeCallbacks)
        val check = object : Runnable {
            override fun run() {
                if (disconnectCheck !== this) return
                if (AppSettings(app).bankSafePaused || ZaloCallAccessibilityService.isServiceConnected) {
                    disconnectCheck = null
                    return
                }
                val listed = PermissionHelper.isServiceListed(app)
                if (listed != false && SystemClock.elapsedRealtime() < end) {
                    handler.postDelayed(this, 250L)
                    return
                }
                disconnectCheck = null
                if (listed != true) PermissionHelper.pauseForBanking(app)
                else if (restoreStandby) CallRecordingService.startStandby(app)
            }
        }
        disconnectCheck = check
        check.run()
    }

    fun changed(context: Context) {
        val app = context.applicationContext
        recheck?.let { handler.removeCallbacks(it) }
        recheck = null
        val settings = AppSettings(app)
        if (settings.bankSafePaused || ZaloCallAccessibilityService.isServiceConnected) {
            disconnectCheck?.let(handler::removeCallbacks)
            disconnectCheck = null
        }
        if (settings.bankSafePaused) {
            if (pauseSaveFailed) pauseSaveFailed = !settings.beginBankPause()
            if (VoipAudioMonitor.isAttached()) VoipAudioMonitor.detachAll(app)
            RecordingSessionController.releaseWakeLockSafely()
            if (CallRecordingService.hasRecorderNotifications(app)) CallRecordingService.clearRecorderNotifications(app)
        }
        val mode = PermissionHelper.pauseMode(app)
        if (mode == PauseMode.OFF) settings.confirmDisabled()
        if (mode == PauseMode.STOPPING) {
            // The secure setting may lag behind onUnbind, even when the app is hidden.
            recheck = Runnable { changed(app) }.also { handler.postDelayed(it, 300L) }
        } else {
            deadline = 0L
        }
        changes.postValue(Unit)
        ZaloRecTileService.requestRefresh(app)
        runCatching { ZaloRecWidget.refresh(app) }
    }
}
