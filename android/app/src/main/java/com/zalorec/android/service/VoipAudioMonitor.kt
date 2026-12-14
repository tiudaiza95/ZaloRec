package com.zalorec.android.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Single source of truth for Android AudioPlaybackCallback / AudioRecordingCallback signals.
 * Prevents duplicate callback registration and state races between ZaloCallAccessibilityService
 * and the optional CallRecordingService standby fallback.
 */
object VoipAudioMonitor {

    enum class MonitorOwner {
        ACCESSIBILITY,
        STANDBY_FALLBACK
    }

    data class AudioCallSnapshot(
        val hasVoipPlayback: Boolean,
        val hasExternalVoipMic: Boolean,
        val inCommMode: Boolean
    )

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var currentOwner: MonitorOwner? = null
    private var changeListener: ((AudioCallSnapshot) -> Unit)? = null
    private var callbacksRegistered: Boolean = false
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null

    @Volatile
    private var hasVoipPlayback: Boolean = false

    @Volatile
    private var hasExternalVoipMic: Boolean = false

    fun attach(
        context: Context,
        owner: MonitorOwner,
        onChanged: (AudioCallSnapshot) -> Unit
    ) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        synchronized(lock) {
            if (currentOwner == MonitorOwner.ACCESSIBILITY && owner == MonitorOwner.STANDBY_FALLBACK) {
                return
            }
            currentOwner = owner
            changeListener = onChanged

            if (!callbacksRegistered) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val pbCb = object : AudioManager.AudioPlaybackCallback() {
                        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                            hasVoipPlayback = configs?.any {
                                it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
                            } == true
                            dispatchSnapshot(appCtx)
                        }
                    }
                    playbackCallback = pbCb
                    runCatching { am.registerAudioPlaybackCallback(pbCb, mainHandler) }
                }

                val recCb = object : AudioManager.AudioRecordingCallback() {
                    override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                        hasExternalVoipMic = hasExternalVoiceComm(configs)
                        dispatchSnapshot(appCtx)
                    }
                }
                recordingCallback = recCb
                runCatching { am.registerAudioRecordingCallback(recCb, mainHandler) }
                callbacksRegistered = true
            }
        }

        refreshSnapshot(appCtx)
    }

    fun detach(context: Context, owner: MonitorOwner) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        synchronized(lock) {
            if (currentOwner != owner) return
            currentOwner = null
            changeListener = null

            if (callbacksRegistered) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    playbackCallback?.let { runCatching { am.unregisterAudioPlaybackCallback(it) } }
                    playbackCallback = null
                }
                recordingCallback?.let { runCatching { am.unregisterAudioRecordingCallback(it) } }
                recordingCallback = null
                callbacksRegistered = false
            }
            hasVoipPlayback = false
            hasExternalVoipMic = false
        }
    }

    fun refreshSnapshot(context: Context): AudioCallSnapshot {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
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

        return AudioCallSnapshot(
            hasVoipPlayback = hasVoipPlayback,
            hasExternalVoipMic = hasExternalVoipMic,
            inCommMode = isInCommunicationMode(am)
        )
    }

    fun currentSnapshot(context: Context): AudioCallSnapshot {
        val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return AudioCallSnapshot(
            hasVoipPlayback = hasVoipPlayback,
            hasExternalVoipMic = hasExternalVoipMic,
            inCommMode = isInCommunicationMode(am)
        )
    }

    fun isInCommunicationMode(context: Context): Boolean {
        return try {
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            isInCommunicationMode(am)
        } catch (_: Exception) {
            false
        }
    }

    private fun isInCommunicationMode(am: AudioManager): Boolean {
        return try {
            am.mode == AudioManager.MODE_IN_COMMUNICATION || am.mode == AudioManager.MODE_IN_CALL
        } catch (_: Exception) {
            false
        }
    }

    private fun dispatchSnapshot(appCtx: Context) {
        val listener = synchronized(lock) { changeListener } ?: return
        listener.invoke(currentSnapshot(appCtx))
    }

    private fun hasExternalVoiceComm(configs: List<AudioRecordingConfiguration>?): Boolean {
        if (configs.isNullOrEmpty()) return false
        val ownSource = RecordingSessionController.activeCaptureSourceCode()
        return configs.any { cfg ->
            val src = cfg.clientAudioSource
            src == MediaRecorder.AudioSource.VOICE_COMMUNICATION && src != ownSource
        }
    }
}
