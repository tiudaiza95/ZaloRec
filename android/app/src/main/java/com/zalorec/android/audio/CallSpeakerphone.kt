package com.zalorec.android.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import com.zalorec.android.data.AppSettings
import com.zalorec.android.service.DiagnosticLog
import com.zalorec.android.service.LogEvent

/** One Android routing request per call. A Zalo toggle cannot atomically mean "turn on". */
internal class CallSpeakerphone(
    startMs: Long,
    private val enabled: () -> Boolean,
    private val readRoute: () -> Route,
    private val request: () -> Boolean,
    private val release: () -> Unit,
    private val onResult: (Boolean) -> Unit = {}
) {
    enum class Route { SPEAKER, EARPIECE, BLOCKED }

    private var nextCheckMs = startMs + 1_500L
    private var attempted = false
    private var ownsRequest = false
    private var confirmed = false
    private var hint = false

    /** Driven by the existing recording tick. No listeners or timers outlive the call. */
    fun update(nowMs: Long, hasCallEvidence: Boolean): Boolean {
        if (nowMs < nextCheckMs) return hint
        nextCheckMs = nowMs + 1_000L
        val route = runCatching { if (enabled()) readRoute() else Route.BLOCKED }
            .getOrDefault(Route.BLOCKED)
        if (route == Route.BLOCKED || !hasCallEvidence) {
            close()
        } else if (route == Route.SPEAKER) {
            // Do not acquire or clear a speaker route that belongs to Zalo or the user.
            if (!ownsRequest) close() else if (!confirmed) {
                confirmed = true
                onResult(true)
            }
        } else if (!attempted) {
            attempted = true
            ownsRequest = runCatching { request() }.getOrDefault(false)
            // Android accepts requests asynchronously. Give the route time to settle.
        } else if (confirmed) {
            // The user switched back to the earpiece. Respect that choice.
            close()
        } else {
            // Zalo may own MODE_IN_COMMUNICATION and take priority over our request.
            if (!hint) onResult(false)
            releaseRequest()
            hint = true
        }
        return hint
    }

    private fun releaseRequest() {
        if (!ownsRequest) return
        ownsRequest = false
        runCatching { release() }
    }

    fun close() {
        nextCheckMs = Long.MAX_VALUE
        hint = false
        releaseRequest()
    }

    companion object {
        @Suppress("DEPRECATION")
        fun forCall(context: Context, startMs: Long): CallSpeakerphone? {
            val am = context.getSystemService(AudioManager::class.java) ?: return null
            val settings = AppSettings(context)
            var speaker: AudioDeviceInfo? = null
            return CallSpeakerphone(startMs,
                enabled = { settings.autoSpeakerphone && settings.autoRecordZalo && !settings.bankSafePaused },
                readRoute = {
                    val devices = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                        am.availableCommunicationDevices else emptyList()
                    speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    classify(
                        Build.VERSION.SDK_INT, am.mode,
                        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type },
                        devices.map { it.type },
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.communicationDevice?.type else null,
                        am.isSpeakerphoneOn
                    )
                },
                request = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        speaker?.let { am.setCommunicationDevice(it) } == true
                    } else {
                        am.isSpeakerphoneOn = true
                        true
                    }
                },
                release = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.clearCommunicationDevice()
                    else if (am.isSpeakerphoneOn) am.isSpeakerphoneOn = false
                },
                onResult = { DiagnosticLog.event(if (it) LogEvent.speakerApiOk else LogEvent.speakerApiFail) }
            )
        }

        internal fun classify(
            sdk: Int, mode: Int, outputs: List<Int>, devices: List<Int>, current: Int?, legacyOn: Boolean
        ): Route {
            if (mode != AudioManager.MODE_IN_COMMUNICATION ||
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER !in outputs ||
                outputs.any { it == AudioDeviceInfo.TYPE_UNKNOWN || AudioCaptureEngine.isHeadsetOrBluetoothDeviceType(it, sdk) }
            ) return Route.BLOCKED
            if (sdk >= Build.VERSION_CODES.S) {
                if (AudioDeviceInfo.TYPE_BUILTIN_SPEAKER !in devices ||
                    devices.any { it != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE &&
                        it != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && it != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE }
                ) return Route.BLOCKED
                if (current == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
                    current == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE) return Route.SPEAKER
                if (current != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) return Route.BLOCKED
            }
            if (legacyOn) return Route.SPEAKER
            return if (AudioDeviceInfo.TYPE_BUILTIN_EARPIECE in outputs) Route.EARPIECE else Route.BLOCKED
        }
    }
}
