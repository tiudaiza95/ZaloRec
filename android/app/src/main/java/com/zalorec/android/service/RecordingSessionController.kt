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
import com.zalorec.android.model.AudioSourcePref
import com.zalorec.android.model.CallType
import com.zalorec.android.model.RecordingItem
import com.zalorec.android.model.TimestampMark
import com.zalorec.android.util.CallLifecyclePolicy
import com.zalorec.android.util.CallSignals
import com.zalorec.android.util.CallTitleParser
import com.zalorec.android.util.ReacquireAction
import java.io.File

data class RecordingUiState(
    val isStandbyActive: Boolean = false,
    val isRecording: Boolean = false,
    val isAutomatic: Boolean = false,
    val callerName: String = "",
    val callType: CallType = CallType.MANUAL,
    val elapsedSec: Long = 0L,
    val amplitudePercent: Int = 0,
    val bookmarkCount: Int = 0,
    val audioSourceLabel: String = "",
    val silentWarning: Boolean = false,
    val osSilencedWarning: Boolean = false,
    val bluetoothWarning: Boolean = false,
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
    private const val WAKELOCK_TIMEOUT_MS = 3 * 60 * 60 * 1000L

    private val _state = MutableLiveData(RecordingUiState())
    val state: LiveData<RecordingUiState> = _state

    private var engine: AudioCaptureEngine? = null
    private var appContext: Context? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var standbyFlag: Boolean = false
    private var accessibilityConnectedFlag: Boolean = false
    private var manualStoppedInCurrentCall: Boolean = false
    private var segmentNumber: Int = 1
    private var activeFile: File? = null
    private var isAutomaticSession: Boolean = false
    private var activeCallerName: String = ""
    private var activeCallType: CallType = CallType.MANUAL
    private var startedAtMs: Long = 0L
    private var activeSourceLabel: String = ""
    private val liveBookmarks = mutableListOf<TimestampMark>()
    private var zeroMeterTicks: Int = 0
    private var silencedTicks: Int = 0
    private var silentWarningTriggered: Boolean = false
    private var osSilencedWarningTriggered: Boolean = false
    private var reacquireAttempted: Boolean = false
    private var speakerphoneTriggeredForSession: Boolean = false
    private var tickCallback: ((RecordingUiState) -> Unit)? = null

    private val tickerRunnable = object : Runnable {
        override fun run() {
            var snapshot: RecordingUiState?
            var needsReacquire = false
            var ctxForSpeaker: Context? = null

            synchronized(lock) {
                val eng = engine
                val ctx = appContext
                if (eng == null || !eng.isRunning || ctx == null) {
                    snapshot = null
                } else {
                    val elapsed = ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L)
                    // Delay speakerphone 1.5s after connect so Zalo initializes VoIP audio cleanly
                    if (isAutomaticSession && !speakerphoneTriggeredForSession && elapsed >= 1L) {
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

                    val silenced = eng.isClientSilencedByOs()
                    if (silenced) {
                        silencedTicks++
                        if (silencedTicks >= 8 && !reacquireAttempted && isAutomaticSession) {
                            needsReacquire = true
                            reacquireAttempted = true
                        } else if (silencedTicks >= 8) {
                            osSilencedWarningTriggered = true
                        }
                    } else {
                        silencedTicks = 0
                        osSilencedWarningTriggered = false
                    }

                    snapshot = RecordingUiState(
                        isStandbyActive = standbyFlag,
                        isRecording = true,
                        isAutomatic = isAutomaticSession,
                        callerName = activeCallerName,
                        callType = activeCallType,
                        elapsedSec = elapsed,
                        amplitudePercent = amp,
                        bookmarkCount = liveBookmarks.size,
                        audioSourceLabel = activeSourceLabel,
                        silentWarning = silentWarningTriggered || osSilencedWarningTriggered,
                        osSilencedWarning = osSilencedWarningTriggered,
                        bluetoothWarning = eng.isBluetoothOutputConnected()
                    )
                    _state.postValue(snapshot)
                }
            }

            ctxForSpeaker?.let { ctx ->
                val settings = AppSettings(ctx)
                engine?.enableSpeakerphoneIfNeeded(settings.autoSpeakerphone)
            }

            if (needsReacquire) {
                attemptReacquireAfterSilence()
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

    fun activeCaptureSourceCode(): Int = synchronized(lock) { engine?.activeSourceCode ?: -1 }

    fun setStandbyActive(active: Boolean) {
        synchronized(lock) {
            standbyFlag = active
            val cur = _state.value ?: RecordingUiState()
            _state.postValue(cur.copy(isStandbyActive = active))
        }
    }

    fun setAccessibilityConnected(connected: Boolean) {
        synchronized(lock) {
            accessibilityConnectedFlag = connected
            if (connected) {
                standbyFlag = false
            }
            val cur = _state.value ?: RecordingUiState()
            _state.postValue(cur.copy(isStandbyActive = standbyFlag))
        }
    }

    fun postErrorNotice(message: String) {
        if (message.isBlank()) return
        synchronized(lock) {
            val cur = _state.value ?: RecordingUiState()
            _state.postValue(cur.copy(isStandbyActive = standbyFlag, errorNotice = message))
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

    fun syncManualStopWithCallSignals(signals: CallSignals) {
        synchronized(lock) {
            if (manualStoppedInCurrentCall && CallLifecyclePolicy.shouldClearManualStop(signals)) {
                manualStoppedInCurrentCall = false
            }
        }
    }

    fun setOnTickCallback(callback: ((RecordingUiState) -> Unit)?) {
        tickCallback = callback
    }

    fun startRecording(
        context: Context,
        automatic: Boolean,
        callerName: String,
        callType: CallType
    ): Result<String> {
        val ctx = context.applicationContext
        val settings = AppSettings(ctx)
        val repo = RecordingRepository.defaultFor(ctx)

        synchronized(lock) {
            if (engine?.isRunning == true) {
                return Result.success(activeSourceLabel)
            }

            appContext = ctx
            val nowMs = System.currentTimeMillis()
            val resolvedCaller = callerName.trim().ifEmpty {
                if (automatic) "Cuộc gọi Zalo" else "Ghi âm trực tiếp"
            }
            val targetFile = repo.uniqueAudioFile(resolvedCaller, nowMs, "m4a")
            val cap = AudioCaptureEngine(ctx)

            val started = cap.start(targetFile, settings.audioSourcePref, settings.autoSpeakerphone)
            if (started.isFailure) {
                val err = started.exceptionOrNull()?.message ?: "Không thể ghi âm lúc này."
                _state.postValue(
                    (_state.value ?: RecordingUiState()).copy(
                        isStandbyActive = standbyFlag,
                        isRecording = false,
                        errorNotice = err
                    )
                )
                return Result.failure(started.exceptionOrNull() ?: RuntimeException(err))
            }

            engine = cap
            activeFile = targetFile
            isAutomaticSession = automatic
            segmentNumber = 1
            activeCallerName = resolvedCaller
            activeCallType = callType
            startedAtMs = nowMs
            activeSourceLabel = started.getOrDefault("")
            liveBookmarks.clear()
            zeroMeterTicks = 0
            silencedTicks = 0
            silentWarningTriggered = false
            osSilencedWarningTriggered = false
            reacquireAttempted = false
            speakerphoneTriggeredForSession = false

            if (settings.vibrateFeedback) {
                vibrateShort(ctx)
            }
            acquireWakeLockLocked(ctx)
            val btConnected = cap.isBluetoothOutputConnected()

            _state.postValue(
                RecordingUiState(
                    isStandbyActive = standbyFlag,
                    isRecording = true,
                    isAutomatic = automatic,
                    callerName = resolvedCaller,
                    callType = callType,
                    elapsedSec = 0L,
                    amplitudePercent = 0,
                    bookmarkCount = 0,
                    audioSourceLabel = activeSourceLabel,
                    silentWarning = false,
                    osSilencedWarning = false,
                    bluetoothWarning = btConnected
                )
            )
            mainHandler.removeCallbacks(tickerRunnable)
            mainHandler.postDelayed(tickerRunnable, 250L)
            return Result.success(activeSourceLabel)
        }
    }

    private fun attemptReacquireAfterSilence() {
        val ctx = appContext ?: return
        val repo = RecordingRepository.defaultFor(ctx)
        val settings = AppSettings(ctx)

        var preservedCapture: com.zalorec.android.audio.CaptureResult? = null
        var preservedCaller = ""
        var preservedType = CallType.VOICE
        var preservedStartMs = 0L
        var preservedEndMs = 0L
        var preservedBookmarks: List<TimestampMark> = emptyList()
        var preservedNotice = ""

        synchronized(lock) {
            val oldEng = engine ?: return
            if (!oldEng.isRunning) return
            val caller = activeCallerName
            val type = activeCallType
            val prevFile = activeFile
            val nowMs = System.currentTimeMillis()

            val action = CallLifecyclePolicy.decideReacquireAction(oldEng.hasCapturedNonZeroAudio)
            if (action == ReacquireAction.PRESERVE_SEGMENT_AND_RESTART) {
                val stopped = oldEng.stop()
                if (stopped != null) {
                    preservedCapture = stopped
                    preservedCaller = "$caller (Phần $segmentNumber)"
                    preservedType = type
                    preservedStartMs = startedAtMs
                    preservedEndMs = nowMs
                    preservedBookmarks = liveBookmarks.toList()
                    segmentNumber++
                    liveBookmarks.clear()
                }
            } else {
                oldEng.stopSilently()
                runCatching { prevFile?.delete() }
            }

            val restartMs = System.currentTimeMillis()
            val newFile = repo.uniqueAudioFile(caller, restartMs, "m4a")
            val fresh = AudioCaptureEngine(ctx)
            val res = fresh.start(newFile, AudioSourcePref.VOICE_RECOGNITION, settings.autoSpeakerphone)
            if (res.isSuccess) {
                engine = fresh
                activeFile = newFile
                startedAtMs = restartMs
                activeSourceLabel = res.getOrDefault("Nhận diện giọng nói")
                zeroMeterTicks = 0
                silencedTicks = 0
                osSilencedWarningTriggered = false
                fresh.enableSpeakerphoneIfNeeded(settings.autoSpeakerphone)
            } else {
                engine = null
                activeFile = null
                mainHandler.removeCallbacks(tickerRunnable)
            }
        }

        val preservedItem = preservedCapture?.let { cap ->
            repo.saveNewRecordingMetadata(
                audioFile = cap.file,
                callerName = preservedCaller,
                callType = preservedType,
                startedAtMs = preservedStartMs,
                endedAtMs = preservedEndMs,
                durationSec = cap.durationSec,
                timestamps = preservedBookmarks,
                audioSourceUsed = cap.audioSourceLabel,
                silentWarning = false
            ).also {
                preservedNotice = "Đã giữ lại phần trước (${CallTitleParser.formatDuration(it.durationSec)}) khi khôi phục luồng thu."
            }
        }

        val failedRestart = synchronized(lock) { engine == null }
        if (failedRestart) {
            releaseWakeLockSafely()
            _state.postValue(
                RecordingUiState(
                    isStandbyActive = standbyFlag,
                    isRecording = false,
                    lastSavedItem = preservedItem,
                    lastSavedNotice = preservedNotice,
                    errorNotice = "Android đang chặn tiếng micro của ứng dụng gọi."
                )
            )
        } else if (preservedItem != null) {
            val cur = _state.value ?: RecordingUiState()
            _state.postValue(
                cur.copy(
                    lastSavedItem = preservedItem,
                    lastSavedNotice = preservedNotice
                )
            )
        }
    }

    fun updateLiveCallInfo(newCallerName: String, newCallType: CallType) {
        synchronized(lock) {
            if (engine?.isRunning != true) return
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
                val cur = _state.value ?: RecordingUiState()
                _state.postValue(cur.copy(callerName = activeCallerName, callType = activeCallType))
            }
        }
    }

    fun addLiveBookmark(label: String = ""): TimestampMark? {
        synchronized(lock) {
            if (engine?.isRunning != true) return null
            val sec = ((System.currentTimeMillis() - startedAtMs) / 1000.0).coerceAtLeast(0.0)
            val markLabel = label.trim().ifEmpty { "Mốc #${liveBookmarks.size + 1}" }
            val mark = TimestampMark(sec, markLabel)
            liveBookmarks.add(mark)
            val cur = _state.value ?: RecordingUiState()
            _state.postValue(cur.copy(bookmarkCount = liveBookmarks.size))
            return mark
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
        val startMs: Long
        val endMs: Long
        val bookmarksCopy: List<TimestampMark>
        val hadSilentWarning: Boolean
        val hadOsSilence: Boolean
        val keepStandby: Boolean

        synchronized(lock) {
            mainHandler.removeCallbacks(tickerRunnable)
            val eng = engine ?: return null
            engine = null
            wasAuto = isAutomaticSession
            baseCaller = activeCallerName
            segNum = segmentNumber
            segmentNumber = 1
            finalType = activeCallType
            startMs = startedAtMs
            endMs = System.currentTimeMillis()
            bookmarksCopy = liveBookmarks.toList()
            hadSilentWarning = silentWarningTriggered
            hadOsSilence = osSilencedWarningTriggered
            keepStandby = standbyFlag
            activeFile = null
            liveBookmarks.clear()
            captureResult = try {
                eng.stop()
            } finally {
                releaseWakeLockLocked()
            }
        }

        val finalCaller = if (segNum > 1) "$baseCaller (Phần $segNum)" else baseCaller

        if (settings.vibrateFeedback) {
            vibrateShort(ctx)
        }

        if (captureResult == null) {
            _state.postValue(
                RecordingUiState(
                    isStandbyActive = keepStandby,
                    isRecording = false,
                    lastSavedNotice = "Cuộc gọi quá ngắn hoặc chưa có âm thanh."
                )
            )
            return null
        }

        if (wasAuto && settings.ignoreShortCalls && captureResult.durationSec < settings.minCallSeconds) {
            runCatching { captureResult.file.delete() }
            _state.postValue(
                RecordingUiState(
                    isStandbyActive = keepStandby,
                    isRecording = false,
                    lastSavedNotice = "Đã bỏ qua cuộc gọi ngắn dưới ${settings.minCallSeconds} giây."
                )
            )
            return null
        }

        val expectedStem = CallTitleParser.buildRecordingStem(finalCaller, startMs)
        var savedFile = captureResult.file
        if (!savedFile.nameWithoutExtension.startsWith(expectedStem)) {
            val betterFile = repo.uniqueAudioFile(finalCaller, startMs, "m4a")
            if (savedFile.renameTo(betterFile)) {
                savedFile = betterFile
            }
        }

        val item = repo.saveNewRecordingMetadata(
            audioFile = savedFile,
            callerName = finalCaller,
            callType = finalType,
            startedAtMs = startMs,
            endedAtMs = endMs,
            durationSec = captureResult.durationSec,
            timestamps = bookmarksCopy,
            audioSourceUsed = captureResult.audioSourceLabel,
            silentWarning = hadOsSilence || (hadSilentWarning && !captureResult.hadNonZeroAudio)
        )

        if (settings.retentionDays > 0) {
            repo.cleanupExpired(settings.retentionDays)
        }

        val notice = if (item.silentWarning) {
            "Đã lưu (${CallTitleParser.formatDuration(item.durationSec)}) — ⚠ Tiếng nhỏ hoặc chưa bật Trợ năng"
        } else {
            "Đã lưu: ${item.callerName} (${CallTitleParser.formatDuration(item.durationSec)})"
        }

        _state.postValue(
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
        val cur = _state.value ?: return
        if (cur.lastSavedNotice.isNotEmpty() || cur.errorNotice.isNotEmpty()) {
            _state.postValue(cur.copy(lastSavedNotice = "", errorNotice = ""))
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
