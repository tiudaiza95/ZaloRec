package com.zalorec.android.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.zalorec.android.model.CallType
import com.zalorec.android.model.LibraryFilter
import com.zalorec.android.model.RecordingItem
import com.zalorec.android.model.TimestampMark
import com.zalorec.android.util.CallTitleParser
import org.json.JSONArray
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
            while (candidate.exists()) {
                candidate = File(recordingsDir, "${stem}_$n.$extension")
                n++
            }
            return candidate
        }
    }

    fun sidecarFile(audioFile: File): File = File(audioFile.parentFile, "${audioFile.name}.json")

    fun listRecordings(): List<RecordingItem> {
        synchronized(lock) {
            if (!recordingsDir.exists()) return emptyList()
            val files = recordingsDir.listFiles { file ->
                file.isFile && !file.name.startsWith(".") &&
                    file.extension.lowercase(Locale.ROOT) in AUDIO_EXTENSIONS
            } ?: return emptyList()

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
        timestamps: List<TimestampMark>,
        audioSourceUsed: String,
        silentWarning: Boolean
    ): RecordingItem {
        synchronized(lock) {
            val iso = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
            val root = JSONObject().apply {
                put("caller_name", callerName.ifBlank { "Cuộc gọi Zalo" })
                put("call_type", callType.wireValue)
                put("started_at", iso.format(Date(startedAtMs)))
                put("ended_at", iso.format(Date(endedAtMs)))
                put("duration", (durationSec * 100.0).toLong() / 100.0)
                put("favorite", false)
                put("note", "")
                put("summary", "")
                put("transcription", "")
                put("audio_source", audioSourceUsed)
                put("silent_warning", silentWarning)
                put("timestamps", serializeTimestamps(timestamps))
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

    fun updateNote(item: RecordingItem, note: String): RecordingItem {
        return updateMetadata(item.file) { obj ->
            obj.put("note", note.trim())
        }
    }

    fun addTimestamp(item: RecordingItem, timeSec: Double, label: String): RecordingItem {
        return updateMetadata(item.file) { obj ->
            val current = parseTimestamps(obj.optJSONArray("timestamps")).toMutableList()
            current.add(TimestampMark(timeSec.coerceAtLeast(0.0), label.trim().ifEmpty { "Điểm quan trọng" }))
            current.sortBy { it.timeSec }
            obj.put("timestamps", serializeTimestamps(current))
        }
    }

    fun removeTimestamp(item: RecordingItem, index: Int): RecordingItem {
        return updateMetadata(item.file) { obj ->
            val current = parseTimestamps(obj.optJSONArray("timestamps")).toMutableList()
            if (index in current.indices) {
                current.removeAt(index)
                obj.put("timestamps", serializeTimestamps(current))
            }
        }
    }

    fun saveAiResult(item: RecordingItem, summary: String, transcription: String): RecordingItem {
        return updateMetadata(item.file) { obj ->
            obj.put("summary", summary.trim())
            obj.put("transcription", transcription.trim())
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
                while (targetAudio.exists()) {
                    targetAudio = File(recordingsDir, "${newStem}_$n.$ext")
                    n++
                }
            }

            val oldJson = sidecarFile(item.file)
            val newJson = sidecarFile(targetAudio)
            val meta = readJsonLocked(oldJson)
            meta.put("caller_name", newCallerName.trim().ifEmpty { cleanName })

            var audioMoved = false
            if (targetAudio.absolutePath != item.file.absolutePath) {
                val expectedSize = item.file.length()
                val moved = item.file.renameTo(targetAudio)
                if (!moved) {
                    item.file.copyTo(targetAudio, overwrite = false)
                    if (!targetAudio.isFile || targetAudio.length() != expectedSize) {
                        runCatching { targetAudio.delete() }
                        return loadItemLocked(item.file)
                    }
                    item.file.delete()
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
            val json = sidecarFile(item.file)
            val audioDeleted = if (item.file.exists()) item.file.delete() else true
            if (audioDeleted && json.exists()) {
                json.delete()
            }
            return audioDeleted
        }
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
            for (item in listRecordings()) {
                if (item.favorite) continue
                if (item.lastModifiedMs in 1 until cutoffMs) {
                    if (deleteRecording(item)) removed++
                }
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
                    append(item.note).append(' ')
                    append(item.summary).append(' ')
                    append(item.transcription).append(' ')
                    item.timestamps.forEach { append(it.label).append(' ') }
                }
            )
            tokens.all { searchable.contains(it) }
        }
    }

    fun totalStorageBytes(): Long {
        synchronized(lock) {
            if (!recordingsDir.exists()) return 0L
            return recordingsDir.listFiles()
                ?.filter { it.isFile && it.extension.lowercase(Locale.ROOT) in AUDIO_EXTENSIONS }
                ?.sumOf { it.length() } ?: 0L
        }
    }

    fun formatCallMinutes(item: RecordingItem): String = buildString {
        appendLine("BIÊN BẢN CUỘC GỌI ZALO — ZALOREC")
        appendLine("======================================")
        appendLine("Người gọi   : ${item.callerName}")
        appendLine("Loại cuộc gọi: ${item.callType.labelVi}")
        appendLine("Thời gian   : ${item.startedAt.ifBlank { formatEpoch(item.lastModifiedMs) }}")
        appendLine("Thời lượng  : ${CallTitleParser.formatDuration(item.durationSec)}")
        if (item.note.isNotBlank()) {
            appendLine()
            appendLine("GHI CHÚ:")
            appendLine(item.note)
        }
        if (item.timestamps.isNotEmpty()) {
            appendLine()
            appendLine("CÁC MỐC ĐÁNH DẤU:")
            for (mark in item.timestamps) {
                appendLine("- [${CallTitleParser.formatDuration(mark.timeSec)}] ${mark.label}")
            }
        }
        if (item.summary.isNotBlank()) {
            appendLine()
            appendLine("TÓM TẮT AI:")
            appendLine(item.summary)
        }
        if (item.transcription.isNotBlank()) {
            appendLine()
            appendLine("NỘI DUNG CHÉP LỜI:")
            appendLine(item.transcription)
        }
    }

    private fun updateMetadata(audioFile: File, mutator: (JSONObject) -> Unit): RecordingItem {
        synchronized(lock) {
            val json = sidecarFile(audioFile)
            val obj = readJsonLocked(json)
            if (!obj.has("caller_name")) {
                obj.put("caller_name", inferCallerFromFilename(audioFile.nameWithoutExtension))
            }
            mutator(obj)
            writeJsonAtomicLocked(json, obj)
            return loadItemLocked(audioFile)
        }
    }

    private fun loadItemLocked(file: File): RecordingItem {
        val meta = readJsonLocked(sidecarFile(file))
        val caller = meta.optString("caller_name").ifBlank { inferCallerFromFilename(file.nameWithoutExtension) }
        val callType = CallType.fromWire(meta.optString("call_type"))
        val started = meta.optString("started_at").ifBlank { formatEpoch(file.lastModified()) }
        val ended = meta.optString("ended_at", "")
        val dur = meta.optDouble("duration", 0.0).takeIf { !it.isNaN() && it >= 0.0 } ?: 0.0
        return RecordingItem(
            file = file,
            fileName = file.name,
            callerName = caller,
            callType = callType,
            startedAt = started,
            endedAt = ended,
            durationSec = dur,
            sizeBytes = file.length(),
            lastModifiedMs = file.lastModified(),
            favorite = meta.optBoolean("favorite", false),
            note = meta.optString("note", ""),
            summary = meta.optString("summary", ""),
            transcription = meta.optString("transcription", ""),
            timestamps = parseTimestamps(meta.optJSONArray("timestamps")),
            audioSourceUsed = meta.optString("audio_source", ""),
            silentWarning = meta.optBoolean("silent_warning", false)
        )
    }

    private fun readJsonLocked(path: File): JSONObject {
        return try {
            if (!path.isFile) JSONObject() else JSONObject(path.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun writeJsonAtomicLocked(target: File, data: JSONObject) {
        if (target.parentFile?.exists() == false) {
            target.parentFile?.mkdirs()
        }
        val tmp = File(target.parentFile, ".${target.name}.${UUID.randomUUID().toString().take(8)}.writing")
        try {
            tmp.writeText(data.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
            }
        } finally {
            if (tmp.exists()) {
                tmp.delete()
            }
        }
    }

    private fun parseTimestamps(arr: JSONArray?): List<TimestampMark> {
        if (arr == null) return emptyList()
        val result = ArrayList<TimestampMark>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val t = obj.optDouble("time", -1.0)
            if (t >= 0.0 && !t.isNaN()) {
                result.add(TimestampMark(t, obj.optString("label", "Điểm quan trọng")))
            }
        }
        return result.sortedBy { it.timeSec }
    }

    private fun serializeTimestamps(list: List<TimestampMark>): JSONArray {
        val arr = JSONArray()
        for (mark in list) {
            arr.put(JSONObject().apply {
                put("time", (mark.timeSec * 100.0).toLong() / 100.0)
                put("label", mark.label)
            })
        }
        return arr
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

        /**
         * Exports a recording copy to the public Android `Music/ZaloRec` folder via MediaStore
         * so it is visible in the phone's File Manager or Music app.
         */
        fun exportToPublicMusic(context: Context, item: RecordingItem): Uri? {
            if (!item.file.isFile) return null
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, item.fileName)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/ZaloRec")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            return try {
                resolver.openOutputStream(uri)?.use { out ->
                    item.file.inputStream().use { inp -> inp.copyTo(out) }
                }
                val doneValues = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
                resolver.update(uri, doneValues, null, null)
                uri
            } catch (_: Exception) {
                resolver.delete(uri, null, null)
                null
            }
        }
    }
}
