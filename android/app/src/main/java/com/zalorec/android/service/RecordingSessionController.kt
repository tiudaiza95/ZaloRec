package com.zalorec.android.service

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.zalorec.android.audio.AudioCaptureEngine
import com.zalorec.android.data.AppSettings
import com.zalorec.android.data.RecordingRepository
import com.zalorec.android.model.AudioSourceOption
import com.zalorec.android.model.CallDirection
import com.zalorec.android.model.CallType
import com.zalorec.android.model.RecordingItem
import com.zalorec.android.util.CallLifecyclePolicy
import com.zalorec.android.util.CallSignals
import com.zalorec.android.util.CallTitleParser
import com.zalorec.android.util.ReacquireAction
import com.zalorec.android.util.PermissionHelper
import com.zalorec.android.util.SilenceRecovery
import java.io.File

data class RecordingUiState(
    val isStandbyActive: Boolean = false,
    val isRecording: Boolean = false,
    val isAutomatic: Boolean = false,
    val callerName: String = "",
    val callType: CallType = CallType.MANUAL,
    val elapsedSec: Long = 0L,
    val amplitudePercent: Int = 0,
    val silentWarning: Boolean = false,
    val osSilencedWarning: Boolean = false,
    val bluetoothWarning: Boolean = false,
    val refreshOverlay: Boolean = false,
    val needsSpeakerUiTap: Boolean = false,
    val lastSavedItem: RecordingItem? = null,
    val lastSavedNotice: String = "",
    val errorNotice: String = ""
)

/**
 * Application-wide thread-safe coordinator for standby state, active call recording,
 * OS-silence detection (`isClientSilenced`), 1-time stream reacquire, and persistence.
 */
object RecordingSessionController {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val cleanupExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private const val WAKELOCK_TIMEOUT_MS = 3 * 60 * 60 * 1000L

    @Volatile private var latest = RecordingUiState()
    private val _state = MutableLiveData(latest)

    // postValue is asynchronous. A standby handoff in the same loop must copy the
    // state just published by stopAndSave, not the previous recording tick.
    private fun publish(value: RecordingUiState) {
        latest = value
        _state.postValue(value)
    }

    val state: LiveData<RecordingUiState> = _state

    private var engine: AudioCaptureEngine? = null
    private var appContext: Context? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var standbyFlag: Boolean = false
    private var manualStoppedInCurrentCall: Boolean = false
    private var segmentNumber: Int = 1
    private var activeFile: File? = null
    private var isAutomaticSession: Boolean = false
    private var serviceOwned = false
    fun ownedByService(): Boolean = synchronized(lock) { engine != null && serviceOwned }
    fun activeCaptureSessionId(): Int = synchronized(lock) { engine?.activeSessionId() ?: 0 }
    private var activeCallerName: String = ""
    private var activeCallType: CallType = CallType.MANUAL
    private var startedAtMs: Long = 0L
    private var elapsedStartMs: Long = 0L
    private var zeroMeterTicks: Int = 0
    private var recovery = SilenceRecovery(false)
    private var activeDirection: CallDirection? = null
    private var hasCallEvidence = false
    private var silentWarningTriggered: Boolean = false
    private var speakerphoneTriggeredForSession: Boolean = false
    private var pendingSpeakerUiTap: Boolean = false
    private var tickCallback: ((RecordingUiState) -> Unit)? = null

    private val tickerRunnable = object : Runnable {
        override fun run() {
            val current = appContext
            if (current != null && isRecordingNow() &&
                !PermissionHelper.hasMicPermission(current)
            ) {
                val notify = tickCallback
                DiagnosticLog.stop(StopReason.permission)
                stopAndSave()?.let { CallRecordingService.postRecordingSavedNotification(current, it) }
                notify?.invoke(RecordingUiState(isStandbyActive = standbyFlag))
                postErrorNotice("Đã dừng ghi vì quyền micro bị tắt.")
                return
            }
            var snapshot: RecordingUiState?
            var needsReacquire = false
            var ctxForSpeaker: Context? = null

            synchronized(lock) {
                val eng = engine
                val ctx = appContext
                if (eng == null || !eng.isRunning || ctx == null) {
                    snapshot = null
                } else {
                    val elapsedMs = android.os.SystemClock.elapsedRealtime() - elapsedStartMs
                    val elapsed = elapsedMs / 1000L
                    // Delay speakerphone 1.5s after connect so Zalo initializes VoIP audio cleanly
                    if (isAutomaticSession && !speakerphoneTriggeredForSession && elapsedMs >= 1500L) {
                        speakerphoneTriggeredForSession = true
                        ctxForSpeaker = ctx
                    }

                    val amp = eng.pollAmplitudePercent()
                    if (amp == 0) {
                        zeroMeterTicks++
                    } else {
                        zeroMeterTicks = 0
                        silentWarningTriggered = false
                    }
                    if (elapsed >= 6L && zeroMeterTicks >= 24) {
                        silentWarningTriggered = true
                    }

                    val screenOn = ctx.getSystemService(PowerManager::class.java).isInteractive
                    val sample = recovery.update(android.os.SystemClock.elapsedRealtime(),
                        screenOn, eng.isClientSilencedByOs())
                    if (sample.logSilence) DiagnosticLog.event(
                        if (screenOn) LogEvent.osSilenced else LogEvent.osSilencedScreenOff)
                    needsReacquire = sample.retryDue && isAutomaticSession && hasCallEvidence

                    val triggerSpeakerTap = pendingSpeakerUiTap
                    pendingSpeakerUiTap = false

                    snapshot = RecordingUiState(
                        isStandbyActive = standbyFlag,
                        isRecording = true,
                        isAutomatic = isAutomaticSession,
                        callerName = activeCallerName,
                        callType = activeCallType,
                        elapsedSec = elapsed,
                        amplitudePercent = amp,
                        silentWarning = silentWarningTriggered || sample.warning,
                        osSilencedWarning = sample.warning,
                        refreshOverlay = sample.refreshOverlay,
                        needsSpeakerUiTap = triggerSpeakerTap,
                        bluetoothWarning = eng.isBluetoothOutputConnected()
                    )
                    publish(snapshot)
                }
            }

            ctxForSpeaker?.let { ctx ->
                val settings = AppSettings(ctx)
                val speakerOk = engine?.enableSpeakerphoneIfNeeded(settings.autoSpeakerphone) ?: true
                if (settings.autoSpeakerphone) {
                    DiagnosticLog.event(if (speakerOk) LogEvent.speakerApiOk else LogEvent.speakerApiFail)
                    if (!speakerOk) {
                        synchronized(lock) { pendingSpeakerUiTap = true }
                    }
                }
            }

            if (needsReacquire) {
                attemptReacquireAfterSilence()
                if (isRecordingNow()) mainHandler.postDelayed(this, 250L)
                return
            }

            if (snapshot != null) {
                tickCallback?.invoke(snapshot!!)
                mainHandler.postDelayed(this, 250L)
            }
        }
    }

    fun isRecordingNow(): Boolean = synchronized(lock) { engine?.isRunning == true }

    fun isAutomaticNow(): Boolean = synchronized(lock) { engine?.isRunning == true && isAutomaticSession }

    fun isStandbyActiveNow(): Boolean = synchronized(lock) { standbyFlag }

    fun currentFile(): File? = synchronized(lock) { activeFile }

    fun activeCaptureSourceCode(): Int = synchronized(lock) { engine?.activeSourceCode ?: -1 }

    fun setStandbyActive(active: Boolean) {
        synchronized(lock) {
            if (standbyFlag != active) DiagnosticLog.event(if (active) LogEvent.standbyOn else LogEvent.standbyOff)
            standbyFlag = active
            val cur = latest
            publish(cur.copy(isStandbyActive = active))
        }
    }

    fun setAccessibilityConnected(connected: Boolean) {
        synchronized(lock) {
            if (connected && standbyFlag) {
                DiagnosticLog.event(LogEvent.standbyOff)
                standbyFlag = false
            }
            val cur = latest
            publish(cur.copy(isStandbyActive = standbyFlag))
        }
    }

    fun postErrorNotice(message: String) {
        if (message.isBlank()) return
        synchronized(lock) {
            val cur = latest
            publish(cur.copy(isStandbyActive = standbyFlag, errorNotice = message))
        }
    }

    fun markManualStopIfAutomatic() {
        synchronized(lock) {
            if (engine?.isRunning == true && isAutomaticSession) {
                manualStoppedInCurrentCall = true
            }
        }
    }

    fun isManualStoppedInCurrentCall(): Boolean = synchronized(lock) { manualStoppedInCurrentCall }

    fun syncManualStopWithCallSignals(signals: CallSignals): Boolean {
        synchronized(lock) {
            if (manualStoppedInCurrentCall && CallLifecyclePolicy.shouldClearManualStop(signals)) {
                manualStoppedInCurrentCall = false
                return true
            }
            return false
        }
    }

    fun updateCallEvidence(signals: CallSignals) {
        synchronized(lock) {
            hasCallEvidence = signals.hasRealCallEvidence && !signals.hasEndedUiSignal
        }
    }

    fun setOnTickCallback(callback: ((RecordingUiState) -> Unit)?) {
        tickCallback = callback
    }

    fun startRecording(
        context: Context,
        automatic: Boolean,
        callerName: String,
        callType: CallType,
        direction: CallDirection? = null
    ): Result<String> {
        val ctx = context.applicationContext
        val settings = AppSettings(ctx)
        val repo = RecordingRepository.defaultFor(ctx)

        synchronized(lock) {
            if (engine?.isRunning == true) {
                return Result.failure(IllegalStateException("Đã có phiên ghi âm."))
            }

            appContext = ctx
            val nowMs = System.currentTimeMillis()
            val resolvedCaller = CallTitleParser.recordingName(callerName, automatic)
            val targetFile = repo.uniqueAudioFile(resolvedCaller, nowMs, "m4a")
            val cap = AudioCaptureEngine(ctx)

            val started = cap.start(targetFile, settings.audioSource)
            if (started.isFailure) {
                DiagnosticLog.event(LogEvent.startErr)
                val err = started.exceptionOrNull()?.message ?: "Không thể ghi âm lúc này."
                publish(
                    latest.copy(
                        isStandbyActive = standbyFlag,
                        isRecording = false,
                        errorNotice = err
                    )
                )
                return Result.failure(started.exceptionOrNull() ?: RuntimeException(err))
            }

            DiagnosticLog.event(LogEvent.startOk)
            DiagnosticLog.startSource(cap.activeSourceCode)
            serviceOwned = context is CallRecordingService
            engine = cap
            activeFile = targetFile
            isAutomaticSession = automatic
            segmentNumber = 1
            activeCallerName = resolvedCaller
            activeCallType = callType
            startedAtMs = nowMs
            elapsedStartMs = android.os.SystemClock.elapsedRealtime()
            zeroMeterTicks = 0
            recovery = SilenceRecovery(ctx.getSystemService(PowerManager::class.java).isInteractive)
            activeDirection = if (automatic) direction else CallDirection.MANUAL
            hasCallEvidence = automatic
            silentWarningTriggered = false
            speakerphoneTriggeredForSession = false
            pendingSpeakerUiTap = false

            if (settings.vibrateFeedback) {
                vibrateShort(ctx)
            }
            acquireWakeLockLocked(ctx)
            val btConnected = cap.isBluetoothOutputConnected()

            publish(
                RecordingUiState(
                    isStandbyActive = standbyFlag,
                    isRecording = true,
                    isAutomatic = automatic,
                    callerName = resolvedCaller,
                    callType = callType,
                    elapsedSec = 0L,
                    amplitudePercent = 0,
                    silentWarning = false,
                    osSilencedWarning = false,
                    bluetoothWarning = btConnected
                )
            )
            mainHandler.removeCallbacks(tickerRunnable)
            mainHandler.postDelayed(tickerRunnable, 250L)
            return started
        }
    }

    private fun attemptReacquireAfterSilence() {
        val ctx = appContext ?: return
        val repo = RecordingRepository.defaultFor(ctx)
        val settings = AppSettings(ctx)

        var preservedCapture: com.zalorec.android.audio.CaptureResult? = null
        var preservedCaller = ""
        var preservedType = CallType.VOICE
        val preservedDirection: CallDirection?
        val preservedWarning: Boolean
        var preservedStartMs = 0L
        var preservedEndMs = 0L
        var preservedNotice = ""

        synchronized(lock) {
            val oldEng = engine ?: return
            if (!oldEng.isRunning || !isAutomaticSession || !hasCallEvidence) return
            preservedDirection = activeDirection
            preservedWarning = recovery.hadWarning
            val silenced = oldEng.isClientSilencedByOs()
            val screenOn = ctx.getSystemService(PowerManager::class.java).isInteractive
            if (!recovery.beginRetry(android.os.SystemClock.elapsedRealtime(), screenOn, silenced)) {
                if (!screenOn && silenced) DiagnosticLog.event(LogEvent.osSilencedScreenOff)
                return
            }
            val caller = activeCallerName
            val type = activeCallType
            val prevFile = activeFile
            val nowMs = System.currentTimeMillis()

            DiagnosticLog.event(LogEvent.reacquire)
            val action = CallLifecyclePolicy.decideReacquireAction(oldEng.hasCapturedNonZeroAudio)
            if (action == ReacquireAction.PRESERVE_SEGMENT_AND_RESTART) {
                val stopped = oldEng.stop()
                if (stopped != null) {
                    preservedCapture = stopped
                    preservedCaller = CallTitleParser.recordingName(caller, true, segmentNumber)
                    preservedType = type
                    preservedStartMs = startedAtMs
                    preservedEndMs = nowMs
                    segmentNumber++
                }
            } else {
                oldEng.stopSilently()
                runCatching { prevFile?.delete() }
            }

            val restartMs = System.currentTimeMillis()
            val newFile = repo.uniqueAudioFile(CallTitleParser.recordingName(caller, true, segmentNumber), restartMs, "m4a")
            val fresh = AudioCaptureEngine(ctx)
            val res = fresh.start(newFile, AudioSourceOption.AUTO)
            DiagnosticLog.event(if (res.isSuccess) LogEvent.startOk else LogEvent.startErr)
            if (res.isSuccess) {
                DiagnosticLog.startSource(fresh.activeSourceCode)
                engine = fresh
                activeFile = newFile
                startedAtMs = restartMs
                elapsedStartMs = android.os.SystemClock.elapsedRealtime()
                zeroMeterTicks = 0
                silentWarningTriggered = false
                fresh.enableSpeakerphoneIfNeeded(settings.autoSpeakerphone)
            } else {
                engine = null
                activeFile = null
                mainHandler.removeCallbacks(tickerRunnable)
            }
        }

        val preservedItem = preservedCapture?.let { cap ->
            runCatching {
                repo.saveNewRecordingMetadata(
                    audioFile = repo.finalizeAudioName(cap.file, preservedCaller, preservedStartMs),
                    callerName = preservedCaller,
                    callType = preservedType,
                    startedAtMs = preservedStartMs,
                    endedAtMs = preservedEndMs,
                    durationSec = cap.durationSec,
                    audioSourceUsed = cap.audioSourceLabel,
                    silentWarning = preservedWarning,
                    callDirection = preservedDirection
                )
            }.onSuccess {
                DiagnosticLog.saved(it.durationSec)
                preservedNotice = "Đã lưu phần trước khi khôi phục luồng thu."
            }.onFailure {
                preservedNotice = "Đã giữ âm thanh phần trước nhưng không lưu được tên."
            }.getOrNull()
        }

        val failedRestart = synchronized(lock) { engine == null }
        if (failedRestart) {
            releaseWakeLockSafely()
            val onFailure = tickCallback
            tickCallback = null
            onFailure?.invoke(RecordingUiState(isStandbyActive = standbyFlag))
            publish(
                RecordingUiState(
                    isStandbyActive = standbyFlag,
                    isRecording = false,
                    lastSavedItem = preservedItem,
                    lastSavedNotice = preservedNotice,
                    errorNotice = "Android đang chặn tiếng micro của ứng dụng gọi."
                )
            )
        } else if (preservedNotice.isNotEmpty()) {
            val cur = latest
            publish(
                cur.copy(
                    lastSavedItem = preservedItem,
                    lastSavedNotice = preservedNotice
                )
            )
        }
    }

    fun updateLiveCallInfo(newCallerName: String, newCallType: CallType, direction: CallDirection) {
        synchronized(lock) {
            if (engine?.isRunning != true) return
            if (isAutomaticSession && direction == CallDirection.INCOMING) activeDirection = direction
            var changed = false
            if (CallTitleParser.isBetterCallerName(activeCallerName, newCallerName)) {
                activeCallerName = newCallerName.trim()
                changed = true
            }
            if (newCallType.isVideo && (!activeCallType.isVideo || newCallType == CallType.GROUP_VIDEO)) {
                activeCallType = newCallType
                changed = true
            }
            if (changed) {
                val cur = latest
                publish(cur.copy(callerName = activeCallerName, callType = activeCallType))
            }
        }
    }

    fun stopAndSave(): RecordingItem? {
        val ctx = appContext ?: return null
        val settings = AppSettings(ctx)
        val repo = RecordingRepository.defaultFor(ctx)

        val captureResult: com.zalorec.android.audio.CaptureResult?
        val wasAuto: Boolean
        val baseCaller: String
        val segNum: Int
        val finalType: CallType
        val finalDirection: CallDirection?
        val startMs: Long
        val endMs: Long
        val hadSilentWarning: Boolean
        val hadOsSilence: Boolean
        val keepStandby: Boolean

        synchronized(lock) {
            mainHandler.removeCallbacks(tickerRunnable)
            val eng = engine ?: return null
            engine = null
            tickCallback = null
            wasAuto = isAutomaticSession
            baseCaller = activeCallerName
            segNum = segmentNumber
            segmentNumber = 1
            finalType = activeCallType
            finalDirection = activeDirection
            startMs = startedAtMs
            endMs = System.currentTimeMillis()
            hadSilentWarning = silentWarningTriggered
            hadOsSilence = recovery.hadWarning
            keepStandby = standbyFlag
            activeFile = null
            pendingSpeakerUiTap = false
            captureResult = try {
                eng.stop()
            } finally {
                releaseWakeLockLocked()
            }
        }

        val finalCaller = CallTitleParser.recordingName(baseCaller, wasAuto, segNum)

        if (settings.vibrateFeedback) {
            vibrateShort(ctx)
        }

        if (captureResult == null) {
            publish(
                RecordingUiState(
                    isStandbyActive = keepStandby,
                    isRecording = false,
                    lastSavedNotice = if (segNum > 1) "Đã giữ đoạn trước. Đoạn ghi tiếp chưa có âm thanh."
                        else "Cuộc gọi quá ngắn hoặc chưa có âm thanh."
                )
            )
            return null
        }

        if (CallLifecyclePolicy.shouldDiscardShortSegment(wasAuto, settings.ignoreShortCalls,
                captureResult.durationSec, settings.minCallSeconds)) {
            DiagnosticLog.event(LogEvent.discardedShort)
            runCatching { captureResult.file.delete() }
            publish(
                RecordingUiState(
                    isStandbyActive = keepStandby,
                    isRecording = false,
                    lastSavedNotice = if (segNum > 1) "Đã giữ đoạn trước. Đoạn ghi tiếp quá ngắn."
                        else "Đã bỏ qua cuộc gọi ngắn dưới ${settings.minCallSeconds} giây."
                )
            )
            return null
        }

        val item = try {
            repo.saveNewRecordingMetadata(
                audioFile = repo.finalizeAudioName(captureResult.file, finalCaller, startMs),
                callerName = finalCaller,
                callType = finalType,
                startedAtMs = startMs,
                endedAtMs = endMs,
                durationSec = captureResult.durationSec,
                audioSourceUsed = captureResult.audioSourceLabel,
                silentWarning = hadOsSilence || (hadSilentWarning && !captureResult.hadNonZeroAudio),
                callDirection = finalDirection
            )
        } catch (_: Exception) {
            DiagnosticLog.event(LogEvent.saveErr)
            publish(RecordingUiState(isStandbyActive = keepStandby,
                lastSavedNotice = "Đã giữ file âm thanh nhưng không lưu được thông tin bản ghi."))
            return null
        }

        DiagnosticLog.saved(item.durationSec)
        if (settings.retentionDays > 0) {
            val days = settings.retentionDays
            cleanupExecutor.execute { runCatching { repo.cleanupExpired(days) } }
        }

        val notice = if (item.silentWarning) {
            "Đã lưu (${CallTitleParser.formatDuration(item.durationSec)}) — ⚠ Có thể bị nhỏ hoặc mất tiếng"
        } else {
            "Đã lưu: ${item.callerName} (${CallTitleParser.formatDuration(item.durationSec)})"
        }

        publish(
            RecordingUiState(
                isStandbyActive = keepStandby,
                isRecording = false,
                lastSavedItem = item,
                lastSavedNotice = notice
            )
        )
        return item
    }

    fun clearNotices() {
        val cur = latest
        if (cur.lastSavedNotice.isNotEmpty() || cur.errorNotice.isNotEmpty()) {
            publish(cur.copy(lastSavedNotice = "", errorNotice = ""))
        }
    }

    fun releaseWakeLockSafely() {
        synchronized(lock) {
            if (engine?.isRunning != true) {
                releaseWakeLockLocked()
            }
        }
    }

    private fun acquireWakeLockLocked(context: Context) {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZaloRec::ActiveRecordingWakeLock").apply {
                setReferenceCounted(false)
                acquire(WAKELOCK_TIMEOUT_MS)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLockLocked() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        } finally {
            wakeLock = null
        }
    }

    private fun vibrateShort(context: Context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(70L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                @Suppress("DEPRECATION")
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                v.vibrate(VibrationEffect.createOneShot(70L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                @Suppress("DEPRECATION")
                v.vibrate(70L)
            }
        } catch (_: Exception) {
        }
    }
}
