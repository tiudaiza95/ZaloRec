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

    internal class Listeners {
        private val byOwner = mutableMapOf<MonitorOwner, (AudioCallSnapshot) -> Unit>()

        val current: ((AudioCallSnapshot) -> Unit)?
            get() = byOwner[MonitorOwner.ACCESSIBILITY] ?: byOwner[MonitorOwner.STANDBY_FALLBACK]

        fun attach(owner: MonitorOwner, listener: (AudioCallSnapshot) -> Unit) {
            byOwner[owner] = listener
        }

        fun detach(owner: MonitorOwner) {
            byOwner.remove(owner)
        }
    }

    private val listeners = Listeners()
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null

    fun isAttached(): Boolean = synchronized(lock) {
        listeners.current != null || playbackCallback != null || recordingCallback != null
    }

    fun detachAll(context: Context) {
        if (isAttached()) MonitorOwner.entries.forEach { detach(context, it) }
    }

    fun attach(
        context: Context,
        owner: MonitorOwner,
        onChanged: (AudioCallSnapshot) -> Unit
    ) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        synchronized(lock) {
            DiagnosticLog.init(appCtx.filesDir)
            DiagnosticLog.monitor(owner, true)
            listeners.attach(owner, onChanged)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && playbackCallback == null) {
                val pbCb = object : AudioManager.AudioPlaybackCallback() {
                    override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                        if (playbackCallback !== this) return
                        dispatchSnapshot(appCtx)
                    }
                }
                runCatching { am.registerAudioPlaybackCallback(pbCb, mainHandler) }.onSuccess { playbackCallback = pbCb }
            }

            if (recordingCallback == null) {
                val recCb = object : AudioManager.AudioRecordingCallback() {
                    override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                        if (recordingCallback !== this) return
                        dispatchSnapshot(appCtx)
                    }
                }
                runCatching { am.registerAudioRecordingCallback(recCb, mainHandler) }.onSuccess { recordingCallback = recCb }
            }
        }

        refreshSnapshot(appCtx)
    }

    fun detach(context: Context, owner: MonitorOwner) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        synchronized(lock) {
            DiagnosticLog.monitor(owner, false)
            listeners.detach(owner)
            if (listeners.current != null) return

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                playbackCallback?.let { callback ->
                    runCatching { am.unregisterAudioPlaybackCallback(callback) }
                        .onSuccess { playbackCallback = null }
                }
            }
            recordingCallback?.let { callback ->
                runCatching { am.unregisterAudioRecordingCallback(callback) }
                    .onSuccess { recordingCallback = null }
            }
        }
    }

    fun refreshSnapshot(context: Context): AudioCallSnapshot {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val hasVoipPlayback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // SDK 34 exposes usage but no public per-player isActive or volume.
            // Re-query the active list instead of trusting queued callback payloads.
            runCatching {
                am.activePlaybackConfigurations.any {
                    it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
                }
            }.getOrDefault(false)
        } else false
        val hasExternalVoipMic = runCatching {
            hasExternalVoiceComm(am.activeRecordingConfigurations)
        }.getOrDefault(false)

        return AudioCallSnapshot(
            hasVoipPlayback = hasVoipPlayback,
            hasExternalVoipMic = hasExternalVoipMic,
            inCommMode = isInCommunicationMode(am)
        )
    }

    private fun isInCommunicationMode(am: AudioManager): Boolean {
        return try {
            am.mode == AudioManager.MODE_IN_COMMUNICATION || am.mode == AudioManager.MODE_IN_CALL
        } catch (_: Exception) {
            false
        }
    }

    private fun dispatchSnapshot(appCtx: Context) {
        val listener = synchronized(lock) { listeners.current } ?: return
        listener.invoke(refreshSnapshot(appCtx))
    }

    private fun hasExternalVoiceComm(configs: List<AudioRecordingConfiguration>?): Boolean {
        if (configs.isNullOrEmpty()) return false
        val ownSource = RecordingSessionController.activeCaptureSourceCode()
        val ownSession = RecordingSessionController.activeCaptureSessionId()
        return configs.any { cfg ->
            ExternalMic.matches(cfg.clientAudioSource, cfg.clientAudioSessionId, ownSource, ownSession,
                Build.VERSION.SDK_INT >= 29 && cfg.isClientSilenced)
        }
    }
}

internal object ExternalMic {
    fun matches(source: Int, session: Int, ownSource: Int, ownSession: Int, silenced: Boolean): Boolean {
        if (source != MediaRecorder.AudioSource.VOICE_COMMUNICATION || silenced) return false
        // Some OEMs anonymize session IDs. A single indistinguishable stream is never proof.
        if (ownSession > 0 && session > 0) return session != ownSession
        return source != ownSource
    }
}
