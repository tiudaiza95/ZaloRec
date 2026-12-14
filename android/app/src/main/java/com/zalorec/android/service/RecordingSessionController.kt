package com.zalorec.android.service

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.zalorec.android.audio.AudioCaptureEngine
import com.zalorec.android.data.AppSettings
import com.zalorec.android.data.RecordingRepository
import com.zalorec.android.model.CallType
import com.zalorec.android.model.RecordingItem
import com.zalorec.android.model.TimestampMark
import com.zalorec.android.util.CallTitleParser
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
    val lastSavedItem: RecordingItem? = null,
    val lastSavedNotice: String = "",
    val errorNotice: String = ""
)

/**
 * Application-wide thread-safe coordinator for standby state, active call recording,
 * live timer/meter updates, bookmarks, short-call filtering, and repository persistence.
 */
object RecordingSessionController {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private val _state = MutableLiveData(RecordingUiState())
    val state: LiveData<RecordingUiState> = _state

    private var engine: AudioCaptureEngine? = null
    private var appContext: Context? = null

    private var standbyFlag: Boolean = false
    private var activeFile: File? = null
    private var isAutomaticSession: Boolean = false
    private var activeCallerName: String = ""
    private var activeCallType: CallType = CallType.MANUAL
    private var startedAtMs: Long = 0L
    private var activeSourceLabel: String = ""
    private val liveBookmarks = mutableListOf<TimestampMark>()
    private var zeroMeterTicks: Int = 0
    private var silentWarningTriggered: Boolean = false
    private var tickCallback: ((RecordingUiState) -> Unit)? = null

    private val tickerRunnable = object : Runnable {
        override fun run() {
            val snapshot: RecordingUiState?
            synchronized(lock) {
                val eng = engine
                if (eng == null || !eng.isRunning) {
                    snapshot = null
                } else {
                    val elapsed = ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L)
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
                        silentWarning = silentWarningTriggered
                    )
                    _state.postValue(snapshot)
                }
            }
            if (snapshot != null) {
                tickCallback?.invoke(snapshot)
                mainHandler.postDelayed(this, 250L)
            }
        }
    }

    fun isRecordingNow(): Boolean = synchronized(lock) { engine?.isRunning == true }

    fun isAutomaticNow(): Boolean = synchronized(lock) { engine?.isRunning == true && isAutomaticSession }

    fun isStandbyActiveNow(): Boolean = synchronized(lock) { standbyFlag }

    fun setStandbyActive(active: Boolean) {
        synchronized(lock) {
            standbyFlag = active
            val cur = _state.value ?: RecordingUiState()
            _state.postValue(cur.copy(isStandbyActive = active))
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

            val shouldSpeak = automatic && settings.autoSpeakerphone
            val started = cap.start(targetFile, settings.audioSourcePref, shouldSpeak)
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
            activeCallerName = resolvedCaller
            activeCallType = callType
            startedAtMs = nowMs
            activeSourceLabel = started.getOrDefault("")
            liveBookmarks.clear()
            zeroMeterTicks = 0
            silentWarningTriggered = false

            if (settings.vibrateFeedback) {
                vibrateShort(ctx)
            }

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
                    silentWarning = false
                )
            )
            mainHandler.removeCallbacks(tickerRunnable)
            mainHandler.postDelayed(tickerRunnable, 250L)
            return Result.success(activeSourceLabel)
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
        val finalCaller: String
        val finalType: CallType
        val startMs: Long
        val endMs: Long
        val bookmarksCopy: List<TimestampMark>
        val hadSilentWarning: Boolean
        val keepStandby: Boolean

        synchronized(lock) {
            mainHandler.removeCallbacks(tickerRunnable)
            val eng = engine ?: return null
            engine = null
            wasAuto = isAutomaticSession
            finalCaller = activeCallerName
            finalType = activeCallType
            startMs = startedAtMs
            endMs = System.currentTimeMillis()
            bookmarksCopy = liveBookmarks.toList()
            hadSilentWarning = silentWarningTriggered
            keepStandby = standbyFlag
            activeFile = null
            liveBookmarks.clear()
            captureResult = eng.stop()
        }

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

        val item = repo.saveNewRecordingMetadata(
            audioFile = captureResult.file,
            callerName = finalCaller,
            callType = finalType,
            startedAtMs = startMs,
            endedAtMs = endMs,
            durationSec = captureResult.durationSec,
            timestamps = bookmarksCopy,
            audioSourceUsed = captureResult.audioSourceLabel,
            silentWarning = hadSilentWarning && !captureResult.hadNonZeroAudio
        )

        if (settings.retentionDays > 0) {
            repo.cleanupExpired(settings.retentionDays)
        }

        _state.postValue(
            RecordingUiState(
                isStandbyActive = keepStandby,
                isRecording = false,
                lastSavedItem = item,
                lastSavedNotice = "Đã lưu: ${item.callerName} (${CallTitleParser.formatDuration(item.durationSec)})"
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
