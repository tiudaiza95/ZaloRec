package com.zalorec.android.data

import android.content.Context
import android.os.Environment
import com.zalorec.android.model.CallDirection
import com.zalorec.android.model.CallType
import com.zalorec.android.model.LibraryFilter
import com.zalorec.android.model.RecordingItem
import com.zalorec.android.util.CallTitleParser
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Local storage and atomic sidecar JSON metadata manager for ZaloRec Android.
 * Accepts any directory so both Android runtime and JVM unit tests use the exact same code path.
 */
class RecordingRepository(val recordingsDir: File) {

    private val lock: Any = lockForDir(recordingsDir)

    init {
        if (!recordingsDir.exists()) {
            recordingsDir.mkdirs()
        }
    }

    fun uniqueAudioFile(callerName: String, epochMs: Long, extension: String = "m4a"): File {
        synchronized(lock) {
            if (!recordingsDir.exists()) recordingsDir.mkdirs()
            val stem = CallTitleParser.buildRecordingStem(callerName, epochMs)
            var candidate = File(recordingsDir, "$stem.$extension")
            var n = 2
            while (candidate.exists() || sidecarFile(candidate).exists()) {
                candidate = File(recordingsDir, "${stem}_$n.$extension")
                n++
            }
            return candidate
        }
    }

    // Apply a name learned after capture started to either segment, before creating its sidecar.
    internal fun finalizeAudioName(file: File, caller: String, startMs: Long): File = synchronized(lock) {
        val stem = CallTitleParser.buildRecordingStem(caller, startMs)
        if (file.nameWithoutExtension.startsWith(stem)) return@synchronized file
        val target = uniqueAudioFile(caller, startMs, file.extension)
        if (file.renameTo(target)) target else file
    }

    fun sidecarFile(audioFile: File): File = File(audioFile.parentFile, "${audioFile.name}.json")

    private fun audioFilesLocked() = recordingsDir.listFiles { file ->
        file.isFile && !file.name.startsWith(".") && file.extension.lowercase(Locale.ROOT) in AUDIO_EXTENSIONS
    }.orEmpty()

    fun listRecordings(): List<RecordingItem> {
        synchronized(lock) {
            if (!recordingsDir.exists()) return emptyList()
            val files = audioFilesLocked()
            return files
                .sortedByDescending { it.lastModified() }
                .map { loadItemLocked(it) }
        }
    }

    fun findByFile(audioFile: File): RecordingItem? {
        synchronized(lock) {
            if (!audioFile.isFile) return null
            return loadItemLocked(audioFile)
        }
    }

    fun saveNewRecordingMetadata(
        audioFile: File,
        callerName: String,
        callType: CallType,
        startedAtMs: Long,
        endedAtMs: Long,
        durationSec: Double,
        audioSourceUsed: String,
        silentWarning: Boolean,
        callDirection: CallDirection? = if (callType == CallType.MANUAL) CallDirection.MANUAL else null
    ): RecordingItem {
        synchronized(lock) {
            val iso = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
            val root = JSONObject().apply {
                put("caller_name", CallTitleParser.recordingName(callerName, callType != CallType.MANUAL))
                put("call_type", callType.wireValue)
                callDirection?.let { put("call_direction", it.wireValue) }
                put("started_at", iso.format(Date(startedAtMs)))
                put("ended_at", iso.format(Date(endedAtMs)))
                put("duration", (durationSec * 100.0).toLong() / 100.0)
                put("favorite", false)
                put("audio_source", audioSourceUsed)
                put("silent_warning", silentWarning)
            }
            writeJsonAtomicLocked(sidecarFile(audioFile), root)
            return loadItemLocked(audioFile)
        }
    }

    fun toggleFavorite(item: RecordingItem): RecordingItem {
        return updateMetadata(item.file) { obj ->
            obj.put("favorite", !obj.optBoolean("favorite", false))
        }
    }

    fun renameRecording(item: RecordingItem, newCallerName: String): RecordingItem {
        synchronized(lock) {
            if (!item.file.isFile) return item
            val cleanName = CallTitleParser.sanitizeCallerForFilename(newCallerName)
            val ext = item.file.extension.ifEmpty { "m4a" }
            val oldStem = item.file.nameWithoutExtension
            val suffix = extractDateSuffix(oldStem)
            val newStem = if (suffix != null) "$cleanName - $suffix" else cleanName

            var targetAudio = File(recordingsDir, "$newStem.$ext")
            if (targetAudio.absolutePath != item.file.absolutePath) {
                var n = 2
                while (targetAudio.exists() || sidecarFile(targetAudio).exists()) {
                    targetAudio = File(recordingsDir, "${newStem}_$n.$ext")
                    n++
                }
            }

            val oldJson = sidecarFile(item.file)
            val newJson = sidecarFile(targetAudio)
            val meta = readJsonLocked(oldJson) ?: error("Không đọc được thông tin bản ghi.")
            meta.put("caller_name", newCallerName.trim().ifEmpty { cleanName })

            var audioMoved = false
            if (targetAudio.absolutePath != item.file.absolutePath) {
                val expectedSize = item.file.length()
                val moved = item.file.renameTo(targetAudio)
                if (!moved) {
                    item.file.copyTo(targetAudio, overwrite = false)
                    if (!targetAudio.isFile || targetAudio.length() != expectedSize) {
                        runCatching { targetAudio.delete() }
                        error("Không thể sao chép bản ghi.")
                    }
                    if (!item.file.delete()) {
                        targetAudio.delete()
                        error("Không thể đổi tên bản ghi.")
                    }
                }
                audioMoved = true
            }

            try {
                writeJsonAtomicLocked(newJson, meta)
            } catch (e: Exception) {
                if (audioMoved && targetAudio.isFile && !item.file.exists()) {
                    runCatching { targetAudio.renameTo(item.file) }
                }
                throw e
            }

            if (oldJson.absolutePath != newJson.absolutePath && oldJson.exists()) {
                runCatching { oldJson.delete() }
            }
            return loadItemLocked(targetAudio)
        }
    }

    fun deleteRecording(item: RecordingItem): Boolean {
        synchronized(lock) {
            return deleteFileLocked(item.file)
        }
    }

    private fun deleteFileLocked(file: File): Boolean {
        if (file.exists() && !file.delete()) return false
        sidecarFile(file).delete()
        return true
    }

    /**
     * Deletes recordings older than `retentionDays`, always preserving starred/favorite recordings.
     */
    fun cleanupExpired(retentionDays: Int, nowMs: Long = System.currentTimeMillis()): Int {
        if (retentionDays <= 0) return 0
        val cutoffMs = nowMs - retentionDays.toLong() * 86_400_000L
        val staleTempCutoffMs = nowMs - 5 * 60_000L
        var removed = 0
        synchronized(lock) {
            recordingsDir.listFiles { file ->
                file.isFile && file.name.startsWith(".") && file.name.endsWith(".writing")
            }?.forEach { tmp ->
                if (tmp.lastModified() in 1 until staleTempCutoffMs) {
                    runCatching { tmp.delete() }
                }
            }
            for (file in audioFilesLocked()) {
                if (file.lastModified() !in 1 until cutoffMs) continue
                // A damaged sidecar may still belong to a favorite. Never guess in cleanup.
                val meta = readJsonLocked(sidecarFile(file)) ?: continue
                if (meta.optBoolean("favorite", false)) continue
                if (deleteFileLocked(file)) removed++
            }
        }
        return removed
    }

    fun filterAndSearch(
        items: List<RecordingItem>,
        query: String,
        filter: LibraryFilter
    ): List<RecordingItem> {
        val byFilter = when (filter) {
            LibraryFilter.ALL -> items
            LibraryFilter.VIDEO -> items.filter { it.callType.isVideo }
            LibraryFilter.VOICE -> items.filter { it.callType == CallType.VOICE || it.callType == CallType.MANUAL }
            LibraryFilter.FAVORITE -> items.filter { it.favorite }
        }
        val plainQuery = CallTitleParser.plain(query)
        if (plainQuery.isEmpty()) return byFilter
        val tokens = plainQuery.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return byFilter.filter { item ->
            val searchable = CallTitleParser.plain(
                buildString {
                    append(item.callerName).append(' ')
                    append(item.fileName).append(' ')
                }
            )
            tokens.all { searchable.contains(it) }
        }
    }

    private fun updateMetadata(audioFile: File, mutator: (JSONObject) -> Unit): RecordingItem {
        synchronized(lock) {
            val json = sidecarFile(audioFile)
            check(audioFile.isFile) { "Không tìm thấy bản ghi." }
            val obj = readJsonLocked(json) ?: error("Không đọc được thông tin bản ghi.")
            if (!obj.has("caller_name")) {
                obj.put("caller_name", inferCallerFromFilename(audioFile.nameWithoutExtension))
            }
            mutator(obj)
            writeJsonAtomicLocked(json, obj)
            return loadItemLocked(audioFile)
        }
    }

    private fun loadItemLocked(file: File): RecordingItem {
        val meta = readJsonLocked(sidecarFile(file)) ?: JSONObject()
        val caller = meta.optString("caller_name").ifBlank { inferCallerFromFilename(file.nameWithoutExtension) }
        val callType = CallType.fromWire(meta.optString("call_type"))
        val started = meta.optString("started_at").ifBlank { formatEpoch(file.lastModified()) }
        val dur = meta.optDouble("duration", 0.0).takeIf { !it.isNaN() && it >= 0.0 } ?: 0.0
        return RecordingItem(
            file = file,
            fileName = file.name,
            callerName = CallTitleParser.displayName(caller),
            callType = callType,
            startedAt = started,
            durationSec = dur,
            sizeBytes = file.length(),
            favorite = meta.optBoolean("favorite", false),
            silentWarning = meta.optBoolean("silent_warning", false),
            callDirection = CallDirection.fromWire(meta.optString("call_direction"))
        )
    }

    private fun readJsonLocked(path: File): JSONObject? {
        return try {
            if (!path.exists()) JSONObject() else JSONObject(path.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun writeJsonAtomicLocked(target: File, data: JSONObject) {
        if (target.parentFile?.exists() == false) {
            target.parentFile?.mkdirs()
        }
        val tmp = File(target.parentFile, ".${UUID.randomUUID().toString().take(8)}.writing")
        try {
            tmp.writeText(data.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                // Some filesystems cannot rename directly over a destination.
                val backup = File(target.parentFile, tmp.name + ".bak")
                check(target.isFile && target.renameTo(backup)) { "Không thể lưu thông tin bản ghi." }
                if (!tmp.renameTo(target)) {
                    backup.renameTo(target)
                    error("Không thể lưu thông tin bản ghi.")
                }
                backup.delete()
            }
        } finally {
            if (tmp.exists()) {
                tmp.delete()
            }
        }
    }

    private fun inferCallerFromFilename(stem: String): String {
        val m = Regex("^(.+?)\\s+-\\s+\\d{2}h\\d{2}m\\d{2}s\\s+-\\s+\\d{2}-\\d{2}-\\d{4}").find(stem)
        return m?.groupValues?.getOrNull(1)?.trim()?.ifEmpty { stem } ?: stem
    }

    private fun extractDateSuffix(stem: String): String? {
        val m = Regex("(\\d{2}h\\d{2}m\\d{2}s\\s+-\\s+\\d{2}-\\d{2}-\\d{4})$").find(stem)
        return m?.groupValues?.getOrNull(1)
    }

    private fun formatEpoch(ms: Long): String {
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(ms))
    }

    companion object {
        private val AUDIO_EXTENSIONS = setOf("m4a", "mp3", "wav", "3gp", "aac")
        private val DIR_LOCKS = ConcurrentHashMap<String, Any>()

        private fun lockForDir(dir: File): Any {
            val key = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            return DIR_LOCKS.computeIfAbsent(key) { Any() }
        }

        fun defaultFor(context: Context): RecordingRepository {
            val extMusic = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
            val baseDir = extMusic ?: context.filesDir
            return RecordingRepository(File(baseDir, "ZaloRec"))
        }

        fun formatSize(bytes: Long): String {
            if (bytes < 1024L) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024.0) return String.format(Locale.ROOT, "%.0f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024.0) return String.format(Locale.ROOT, "%.1f MB", mb)
            return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0)
        }
    }
}
