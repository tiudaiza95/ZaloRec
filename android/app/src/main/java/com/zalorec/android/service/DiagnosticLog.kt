package com.zalorec.android.service

import com.zalorec.android.model.CallType
import com.zalorec.android.util.CallSignals
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

internal enum class LogEvent {
    accessibilityOn, accessibilityOff, standbyOn, standbyOff, scheduleStart, cancelStart,
    startOk, startErr, fallbackA11yStart, osSilenced, osSilencedScreenOff, discardedShort, saveErr,
    promotionBlockedSecurity, promotionBlockedBackground, promotionBlockedOther, overlayErr,
    bankPause, bankResume, speakerApiOk, speakerApiFail
}

internal enum class StopReason { chat, ended, grace, disabled, permission, manual, disconnected, destroyed }
internal enum class Sample { event, watchdog, audio, pending, standby }

/** No public free-form logging: UI strings, exceptions, file paths and caller names cannot enter the log. */
internal object DiagnosticLog {
    private var file: File? = null
    private val lines = ArrayDeque<String>()
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "diagnostics").apply { isDaemon = true } }
    private var queued = false
    private var previous = ""
    private const val LIMIT = 100
    private const val MAX_BYTES = 31 * 1024

    @Synchronized fun init(dir: File) {
        val target = File(dir, "diagnostic.log")
        if (file == target) return
        file = target
        lines.clear()
        previous = ""
        runCatching {
            if (target.length() > MAX_BYTES) target.delete()
            else if (target.isFile) target.readLines().takeLast(LIMIT).forEach { lines.addLast(it) }
        }
    }

    fun event(value: LogEvent) = append(value.name)
    fun stop(reason: StopReason) = append("stopTrigger(reason=$reason)")
    fun saved(seconds: Double) = append("saved(sec=${seconds.toLong()})")
    fun startSource(sourceCode: Int) = append("startSrc(code=$sourceCode)")
    fun reacquire(from: Int, to: Int) = append("reacquire(from=$from,to=$to)")
    fun monitor(owner: VoipAudioMonitor.MonitorOwner, attached: Boolean) =
        append("VoipAudioMonitor ${if (attached) "attach" else "detach"} $owner")

    @Synchronized fun detection(
        source: Sample, inZalo: Boolean, chat: Boolean, type: CallType, s: CallSignals,
        manualStop: Boolean, screenOn: Boolean
    ) {
        val state = "inZalo=$inZalo chatScreen=$chat activeUi=${s.hasActiveCallUi} " +
            "ringing=${s.isRingingOnlyUi} ended=${s.hasEndedUiSignal} callType=$type " +
            "voipPlay=${s.hasVoipPlayback} extMic=${s.hasExternalVoipMic} commMode=${s.inCommMode} " +
            "manualStop=$manualStop screenOn=$screenOn"
        if (state == previous) return
        previous = state
        append("$source $state")
    }

    @Synchronized private fun append(message: String) {
        lines.addLast("${clock.format(Date())} $message")
        while (lines.size > LIMIT) lines.removeFirst()
        queueWrite()
    }

    @Synchronized fun read(): String = lines.joinToString("\n")
    @Synchronized fun clear() {
        lines.clear()
        previous = ""
        queueWrite()
    }

    private fun queueWrite() {
        if (queued) return
        val target = file ?: return
        queued = true
        writer.execute {
            val text = synchronized(this) {
                queued = false
                read()
            }
            runCatching {
                if (text.isEmpty()) target.delete()
                else {
                    val bounded = text.takeLast(MAX_BYTES)
                    // All generated text is ASCII. Limit persisted UTF-8 even after a corrupt file.
                    target.writeBytes(bounded.toByteArray().takeIf { it.size <= MAX_BYTES } ?: byteArrayOf())
                }
            }
        }
    }

    internal fun flush() = writer.submit {}.get()
}
