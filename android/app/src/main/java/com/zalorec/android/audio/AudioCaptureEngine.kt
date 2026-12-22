package com.zalorec.android.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import com.zalorec.android.model.AudioSourceOption
import java.io.File
import kotlin.math.log10

data class CaptureResult(
    val file: File,
    val durationSec: Double,
    val audioSourceLabel: String,
    val hadNonZeroAudio: Boolean
)

/**
 * Reliable Android MediaRecorder AAC (.m4a) engine with VOICE_RECOGNITION-first priority
 * (required for Android 10–16 Accessibility concurrent VoIP capture), `isClientSilenced`
 * monitoring, and delayed Auto-Speakerphone management that never locks MODE_IN_COMMUNICATION.
 */
class AudioCaptureEngine(context: Context) {

    private val appContext = context.applicationContext

    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var startElapsedMs: Long = 0L
    private var activeSourceLabel: String = ""

    @Volatile
    var activeSourceCode: Int = -1
        private set

    private var speakerToggledByUs: Boolean = false
    private var usedCommunicationDeviceApi: Boolean = false
    private var previousSpeakerState: Boolean = false
    private var nonZeroFramesSeen: Boolean = false

    val isRunning: Boolean
        get() = recorder != null

    val hasCapturedNonZeroAudio: Boolean
        get() = nonZeroFramesSeen

    fun start(
        targetFile: File,
        preferredSource: AudioSourceOption = AudioSourceOption.AUTO
    ): Result<String> {
        stopSilently()

        targetFile.parentFile?.mkdirs()
        nonZeroFramesSeen = false

        val candidates = buildSourcePriority(preferredSource)
        var lastError: Exception? = null

        for ((sourceCode, label) in candidates) {
            val mr = try {
                createMediaRecorder()
            } catch (e: Exception) {
                lastError = e
                continue
            }
            try {
                if (targetFile.exists()) targetFile.delete()
                mr.setAudioSource(sourceCode)
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mr.setAudioSamplingRate(44_100)
                mr.setAudioEncodingBitRate(128_000)
                mr.setAudioChannels(1)
                mr.setOutputFile(targetFile.absolutePath)
                mr.prepare()
                mr.start()

                recorder = mr
                outputFile = targetFile
                startElapsedMs = android.os.SystemClock.elapsedRealtime()
                activeSourceLabel = label
                activeSourceCode = sourceCode
                return Result.success(label)
            } catch (e: Exception) {
                lastError = e
                runCatching { mr.reset() }
                runCatching { mr.release() }
            }
        }

        if (targetFile.exists()) targetFile.delete()
        activeSourceCode = -1
        return Result.failure(lastError ?: IllegalStateException("Không thể khởi tạo micro để ghi âm."))
    }

    /**
     * Enables phone speakerphone safely AFTER call audio routing settles (never hijacks initial VoIP setup),
     * skipping when wired or Bluetooth headphones are connected.
     * Returns true when speakerphone is active, skipped intentionally, or not requested.
     */
    fun enableSpeakerphoneIfNeeded(autoSpeakerphone: Boolean): Boolean {
        if (!autoSpeakerphone || recorder == null) return true
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (isHeadsetOrBluetoothConnected(audioManager)) return true
        if (isSpeakerphoneActuallyOn(audioManager)) return true
        if (speakerToggledByUs) return false
        enableSpeakerphoneSafely(audioManager)
        return isSpeakerphoneActuallyOn(audioManager)
    }

    fun isSpeakerphoneActuallyOn(): Boolean {
        return try {
            val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            isSpeakerphoneActuallyOn(audioManager)
        } catch (_: Exception) {
            false
        }
    }

    private fun isSpeakerphoneActuallyOn(audioManager: AudioManager): Boolean {
        return try {
            val commOn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            } else {
                false
            }
            @Suppress("DEPRECATION")
            commOn || audioManager.isSpeakerphoneOn
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Returns true on Android 10+ (API 29+) if Android AudioPolicyService is silencing our
     * active recording stream due to VoIP audio concurrency restrictions.
     */
    fun isClientSilencedByOs(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val src = activeSourceCode
        if (src < 0 || recorder == null) return false
        return try {
            recorder?.activeRecordingConfiguration?.let { return it.isClientSilenced }
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val configs = am.activeRecordingConfigurations
            val matching = configs.filter { it.clientAudioSource == src }
            matching.isNotEmpty() && matching.all { it.isClientSilenced }
        } catch (_: Exception) {
            false
        }
    }

    fun activeSessionId(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        return runCatching { recorder?.activeRecordingConfiguration?.clientAudioSessionId ?: 0 }.getOrDefault(0)
    }

    fun pollAmplitudePercent(): Int {
        val mr = recorder ?: return 0
        val amp = try {
            mr.maxAmplitude
        } catch (_: Exception) {
            0
        }
        if (amp > 25) {
            nonZeroFramesSeen = true
        }
        if (amp <= 0) return 0
        val db = 20.0 * log10(amp.toDouble().coerceAtLeast(1.0))
        val norm = ((db - 20.0) / 70.0 * 100.0).toInt()
        return norm.coerceIn(2, 100)
    }

    fun stop(): CaptureResult? {
        val file = outputFile ?: return null
        val elapsedSec = ((android.os.SystemClock.elapsedRealtime() - startElapsedMs) / 1000.0)
            .coerceAtLeast(0.0)

        val mr = recorder
        recorder = null
        outputFile = null
        activeSourceCode = -1

        var stopFailed = false
        if (mr != null) {
            try {
                mr.stop()
            } catch (_: RuntimeException) {
                stopFailed = true
            } catch (_: Exception) {
                stopFailed = true
            } finally {
                runCatching { mr.reset() }
                runCatching { mr.release() }
            }
        }
        restoreSpeakerphoneSafely()

        if (stopFailed || !file.isFile || file.length() < 512L) {
            runCatching { file.delete() }
            return null
        }

        val probedSec = probeDurationSeconds(file)
        val finalSec = if (probedSec > 0.2) probedSec else elapsedSec
        return CaptureResult(
            file = file,
            durationSec = finalSec,
            audioSourceLabel = activeSourceLabel,
            hadNonZeroAudio = nonZeroFramesSeen
        )
    }

    fun stopSilently() {
        val mr = recorder
        recorder = null
        outputFile = null
        activeSourceCode = -1
        if (mr != null) {
            try {
                mr.stop()
            } catch (_: RuntimeException) {
            } catch (_: Exception) {
            } finally {
                runCatching { mr.reset() }
                runCatching { mr.release() }
            }
        }
        restoreSpeakerphoneSafely()
    }

    private fun createMediaRecorder(): MediaRecorder {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(appContext)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
    }

    fun isBluetoothOutputConnected(): Boolean {
        return try {
            val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            outputs.any { dev -> isBluetoothDeviceType(dev.type, Build.VERSION.SDK_INT) }
        } catch (_: Exception) {
            false
        }
    }

    private fun isHeadsetOrBluetoothConnected(audioManager: AudioManager): Boolean {
        return try {
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            outputs.any { dev -> isHeadsetOrBluetoothDeviceType(dev.type, Build.VERSION.SDK_INT) }
        } catch (_: Exception) {
            false
        }
    }

    private fun enableSpeakerphoneSafely(audioManager: AudioManager) {
        try {
            usedCommunicationDeviceApi = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                if (speaker != null && audioManager.setCommunicationDevice(speaker)) {
                    usedCommunicationDeviceApi = true
                    speakerToggledByUs = true
                    if (isSpeakerphoneActuallyOn(audioManager)) {
                        return
                    }
                }
            }
            @Suppress("DEPRECATION")
            previousSpeakerState = audioManager.isSpeakerphoneOn
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = true
            speakerToggledByUs = true
        } catch (_: Exception) {
            speakerToggledByUs = false
            usedCommunicationDeviceApi = false
        }
    }

    private fun restoreSpeakerphoneSafely() {
        if (!speakerToggledByUs) return
        val usedCommApi = usedCommunicationDeviceApi
        speakerToggledByUs = false
        usedCommunicationDeviceApi = false
        try {
            val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (usedCommApi && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = previousSpeakerState
            }
        } catch (_: Exception) {
        }
    }

    private fun probeDurationSeconds(file: File): Double {
        val mmr = runCatching { MediaMetadataRetriever() }.getOrNull() ?: return 0.0
        return try {
            mmr.setDataSource(file.absolutePath)
            val msStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            (msStr?.toLongOrNull() ?: 0L) / 1000.0
        } catch (_: Exception) {
            0.0
        } finally {
            runCatching { mmr.release() }
        }
    }

    companion object {
        internal fun buildSourcePriority(option: AudioSourceOption = AudioSourceOption.AUTO): List<Pair<Int, String>> {
            val voiceRec = MediaRecorder.AudioSource.VOICE_RECOGNITION to "Nhận diện giọng nói"
            val unprocessed = MediaRecorder.AudioSource.UNPROCESSED to "Micro thô"
            val mic = MediaRecorder.AudioSource.MIC to "Micro chuẩn"
            val voiceComm = MediaRecorder.AudioSource.VOICE_COMMUNICATION to "Đàm thoại VoIP"
            val camcorder = MediaRecorder.AudioSource.CAMCORDER to "Micro quay phim"

            return when (option) {
                AudioSourceOption.AUTO -> listOf(voiceRec, mic, voiceComm)
                AudioSourceOption.UNPROCESSED -> listOf(unprocessed, voiceRec, mic, voiceComm)
                AudioSourceOption.MIC -> listOf(mic, voiceRec, voiceComm)
                AudioSourceOption.VOICE_COMMUNICATION -> listOf(voiceComm, voiceRec, mic)
                AudioSourceOption.CAMCORDER -> listOf(camcorder, voiceRec, mic, voiceComm)
            }
        }

        internal fun isHeadsetOrBluetoothDeviceType(type: Int, sdkInt: Int): Boolean {
            if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                type == AudioDeviceInfo.TYPE_USB_ACCESSORY
            ) {
                return true
            }
            if (sdkInt >= Build.VERSION_CODES.O && type == AudioDeviceInfo.TYPE_USB_HEADSET) {
                return true
            }
            return isBluetoothDeviceType(type, sdkInt)
        }

        internal fun isBluetoothDeviceType(type: Int, sdkInt: Int): Boolean {
            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            ) {
                return true
            }
            return (sdkInt >= Build.VERSION_CODES.P && type == AudioDeviceInfo.TYPE_HEARING_AID) ||
                (sdkInt >= Build.VERSION_CODES.S && (type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
        }
    }
}
