package com.zalorec.android.util

import com.zalorec.android.model.CallDetectionResult
import com.zalorec.android.model.CallType
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Conservative Vietnamese/English Zalo call screen analyzer and safe filename builder.
 * Mirrors ZaloRec desktop's `recording_names.py` and `zalo_detector.py` heuristics,
 * extended for Android `com.zing.zalo` Accessibility node hierarchies.
 */
object CallTitleParser {

    private val DIACRITICS_REGEX = Regex("\\p{Mn}+")
    private val INVALID_FILENAME_REGEX = Regex("[<>:\"/\\\\|?*\\x00-\\x1f\\x7f]")
    private val MULTISPACE_REGEX = Regex("\\s+")
    private val TRAILING_TIMER_REGEX = Regex("\\s*(?:[-–—|]\\s*)?\\(?\\d{1,2}:\\d{2}(?::\\d{2})?\\)?\\s*$")
    private val PURE_TIMER_REGEX = Regex("^\\d{1,2}:\\d{2}(?::\\d{2})?$")
    private val TRAILING_ZALO_REGEX = Regex("\\s*[-–—|]\\s*Zalo\\s*$", RegexOption.IGNORE_CASE)
    private val LEADING_ZALO_REGEX = Regex("^Zalo\\s*[-–—|]\\s*", RegexOption.IGNORE_CASE)

    private const val CALL_LABEL_PATTERN =
        "(?:cuộc gọi(?: video nhóm| thoại đến| video đến| đến| đi| video| thoại| nhóm)?" +
            "|đang gọi(?: video| thoại)?|gọi video nhóm|gọi video|gọi thoại|gọi nhóm" +
            "|zalo video|zalo meeting|chia sẻ màn hình|đang chia sẻ màn hình" +
            "|incoming call|outgoing call|group video call|video call|voice call|group call" +
            "|screen share|sharing screen|calling|zalo call)"

    private val CALL_PREFIX_REGEX = Regex(
        "^$CALL_LABEL_PATTERN\\s*(?:[-–—|:]\\s*|(?:với|từ|with|from|to)\\s+)(.+)$",
        RegexOption.IGNORE_CASE
    )
    private val CALL_SUFFIX_REGEX = Regex(
        "^(.+?)\\s*[-–—|]\\s*$CALL_LABEL_PATTERN$",
        RegexOption.IGNORE_CASE
    )

    private val TRANSIENT_TITLES_PLAIN = setOf(
        "zalo", "zavi", "cuoc goi", "cuoc goi den", "cuoc goi di", "cuoc goi video",
        "cuoc goi video nhom", "cuoc goi thoai", "cuoc goi nhom", "dang goi",
        "dang goi video", "dang goi thoai", "goi video", "goi video nhom", "goi thoai",
        "goi nhom", "zalo video", "zalo meeting", "chia se man hinh", "dang chia se man hinh",
        "incoming call", "outgoing call", "group video call", "video call", "voice call",
        "group call", "screen share", "sharing screen", "calling", "zalo call",
        "dang ket noi", "dang do chuong", "cho phan hoi", "dang cho", "dang do chuong...",
        "cuoc goi ket thuc", "da ket thuc", "khong tra loi", "khong bat may",
        "ringing", "connecting", "reconnecting", "call ended", "missed call",
        "dang ket noi lai", "chat luong mang kem", "cuoc goi nho", "dang nghe"
    )

    private val CALL_PATTERNS = listOf(
        "cuoc goi den", "cuoc goi di", "dang goi", "goi thoai", "goi video",
        "cuoc goi video", "cuoc goi thoai", "cuoc goi nhom", "goi nhom",
        "goi video nhom", "cuoc goi video nhom",
        "incoming call", "outgoing call", "video call", "voice call",
        "group call", "group video", "zalo video", "zalo meeting", "zavi",
        "chia se man hinh", "dang chia se man hinh", "screen share", "sharing screen",
        "zalo call", "calling", "ringing", "in a call"
    )

    private val VIDEO_PATTERNS = listOf(
        "goi video", "cuoc goi video", "video call", "zalo video",
        "chia se man hinh", "dang chia se man hinh", "screen share", "sharing screen",
        "bat camera", "tat camera", "lat camera", "doi camera", "camera", "thu nho video"
    )

    private val GROUP_PATTERNS = listOf(
        "cuoc goi nhom", "goi nhom", "goi video nhom", "cuoc goi video nhom",
        "group call", "group video", "zalo meeting", "zavi"
    )

    private val ENDED_PATTERNS = listOf(
        "cuoc goi ket thuc", "da ket thuc", "cuoc goi da ket thuc",
        "call ended", "call finished", "khong tra loi", "khong bat may", "may ban",
        "khong nghe may", "cuoc goi nho", "cuoc goi bi huy", "da huy", "da tu choi", "huy cuoc goi thanh cong", "khong lien lac duoc",
        "may dang ban", "dang ban", "missed call", "call cancelled", "call canceled", "call declined",
        "no answer", "busy", "did not answer"
    )

    private val NON_CALL_UI_PATTERNS = listOf(
        "tin nhan", "cai dat", "settings", "photo viewer", "image viewer", "file picker",
        "danh ba", "lich su", "lich su cuoc goi", "call history", "nhap tin nhan",
        "chia se tep", "chia se anh", "chia se tin nhan", "chia se lien ket", "chia se vi tri",
        "trang ca nhan", "thong tin", "dang nhap", "login", "kham pha", "nhat ky",
        "nhom chat", "group chat", "tim kiem"
    )

    private val HISTORY_BUBBLE = Regex(
        """(?:cuoc goi (?:di|den|thoai|video|nho)|(?:incoming|outgoing|missed) call)\s+\(?\d{1,2}:\d{2}(?::\d{2})?\)?"""
    )
    private val CHAT_LABELS = setOf(
        "tin nhan", "nhap tin nhan", "nhan tin", "hoi thoai", "danh sach hoi thoai", "tro chuyen",
        "messages", "message", "type a message", "chats", "conversations", "danh ba", "contacts",
        "lich su cuoc goi", "call history"
    )
    private val INCOMING = setOf("cuoc goi den", "cuoc goi thoai den", "cuoc goi video den",
        "incoming call", "incoming voice call", "incoming video call")
    private val ANSWER = setOf("tra loi", "nghe may", "chap nhan", "tu choi", "answer", "accept",
        "reject", "decline", "vuot de tra loi", "cham de tra loi", "swipe to answer")
    private val WAITING = setOf("dang goi", "dang goi video", "dang goi thoai", "dang do chuong",
        "ringing", "calling", "dang ket noi", "cho phan hoi", "connecting", "dialing", "dialling")

    // Labels are passive call evidence only. Neither state nor action text permits a tap.
    private val SPEAKER_ON_LABELS = setOf(
        "loa ngoai", "loa", "speaker", "speakerphone", "bat loa ngoai", "turn on speaker"
    )
    private val SPEAKER_OTHER_LABELS = setOf("loa trong", "earpiece", "tat loa ngoai", "turn off speaker")

    private val CONTROL_BUTTON_LABELS = setOf(
        "ket thuc", "ket thuc cuoc goi", "tat may", "end call", "hang up", "gac may",
        "tat tieng", "bat tieng", "tat mic", "bat mic", "mic", "mute", "unmute", "micro",
        "camera", "bat camera", "tat camera", "lat camera", "doi camera", "switch camera",
        "tra loi", "nghe may", "chap nhan", "answer", "accept",
        "tu choi", "decline", "reject",
        "thu nho", "minimize", "them nguoi", "add", "hieu ung", "effects", "bo loc",
        "chia se man hinh", "dung chia se", "bluetooth", "tai nghe", "gui tin nhan"
    ) + SPEAKER_OTHER_LABELS

    // Count distinct functions, not aliases of the same control.
    private val CONTROLS = listOf(
        setOf("ket thuc", "ket thuc cuoc goi", "tat may", "end call", "gac may", "hang up"),
        SPEAKER_ON_LABELS + SPEAKER_OTHER_LABELS,
        setOf("tat tieng", "bat tieng", "tat mic", "bat mic", "mute", "unmute", "mic"),
        setOf("lat camera", "doi camera", "tat camera", "bat camera", "switch camera", "camera")
    )

    private val CALL_ACTIVITY_CLASS_HINTS = listOf(
        "call", "voip", "zavi", "rtc", "meeting", "videocall", "audiocall", "incall"
    )

    fun isSpeakerButtonLabel(label: String?): Boolean =
        plain(label).trimEnd('.', '…', ' ', ':') in SPEAKER_ON_LABELS

    fun isZaloPackage(name: String): Boolean =
        name == "com.zing.zalo" || name == "vn.com.vng.zavi"

    private val phrasePatterns = (CALL_PATTERNS + VIDEO_PATTERNS + GROUP_PATTERNS + ENDED_PATTERNS +
        NON_CALL_UI_PATTERNS)
        .distinct().associateWith { Regex("(?<!\\w)" + Regex.escape(it) + "(?!\\w)") }

    fun plain(text: String?): String {
        if (text.isNullOrBlank()) return ""
        val lower = text.lowercase(Locale.ROOT).replace('đ', 'd').replace('Đ', 'd')
        val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD)
        return DIACRITICS_REGEX.replace(decomposed, "").trim()
    }

    private fun hasWordPhrase(plainText: String, phrase: String): Boolean {
        return phrasePatterns.getValue(phrase).containsMatchIn(plainText)
    }

    fun callerFromTitle(title: String?, isCallWindow: Boolean = false): String {
        val normalized = Normalizer.normalize(title ?: "", Normalizer.Form.NFC).trim()
        if (normalized.isEmpty()) return ""
        var clean = TRAILING_ZALO_REGEX.replace(normalized, "")
        clean = LEADING_ZALO_REGEX.replace(clean, "")
        clean = TRAILING_TIMER_REGEX.replace(clean, "").trim()
        val cleanNoDots = clean.trimEnd('.', '…', ' ').trim()

        var candidate = ""
        val prefixMatch = CALL_PREFIX_REGEX.matchEntire(cleanNoDots)
        if (prefixMatch != null) {
            candidate = prefixMatch.groupValues[1].trim(' ', '.', '…')
        } else {
            val suffixMatch = CALL_SUFFIX_REGEX.matchEntire(cleanNoDots)
            if (suffixMatch != null) {
                candidate = suffixMatch.groupValues[1].trim(' ', '.', '…')
            }
        }

        if (candidate.isEmpty() && isCallWindow) {
            val p = plain(cleanNoDots)
            if (NON_CALL_UI_PATTERNS.none { hasWordPhrase(p, it) }) {
                candidate = cleanNoDots
            }
        }

        if (candidate.isEmpty()) return ""
        if (PURE_TIMER_REGEX.matches(candidate)) return ""
        val plainCandidate = plain(candidate)
        if (plainCandidate in TRANSIENT_TITLES_PLAIN) return ""
        if (plainCandidate in CONTROL_BUTTON_LABELS || isSpeakerButtonLabel(candidate)) return ""
        if (NON_CALL_UI_PATTERNS.any { hasWordPhrase(plainCandidate, it) }) return ""
        return candidate
    }

    fun classifyCallType(texts: Collection<String>, className: String = ""): CallType {
        val combinedPlain = texts.joinToString(" | ") { plain(it) }
        val cls = className.lowercase(Locale.ROOT)
        if (cls.contains("zavi") || cls.contains("group") || cls.contains("meeting") ||
            GROUP_PATTERNS.any { hasWordPhrase(combinedPlain, it) }
        ) {
            return CallType.GROUP_VIDEO
        }
        if (cls.contains("video") || VIDEO_PATTERNS.any { hasWordPhrase(combinedPlain, it) }) {
            return CallType.VIDEO
        }
        return CallType.VOICE
    }

    /**
     * Evaluates extracted text fragments from an Accessibility window belonging to Zalo
     * to determine whether a Voice/Video call is currently active, ringing, or ended.
     */
    fun analyzeZaloScreen(
        packageName: String,
        className: String,
        visibleTexts: List<String>,
        isInCommunicationMode: Boolean,
        hasEditText: Boolean = false
    ): CallDetectionResult {
        val pkg = packageName.lowercase(Locale.ROOT)
        if (!isZaloPackage(pkg)) {
            return CallDetectionResult(false, false, false, CallType.VOICE, "", "not_zalo")
        }

        val cleanedTexts = visibleTexts
            .map { Normalizer.normalize(it, Normalizer.Form.NFC).trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        val labels = cleanedTexts.map { plain(it).trimEnd('.', '…', ' ', ':') }
        val cls = className.lowercase(Locale.ROOT)
        val chat = hasEditText || cls.endsWith("edittext") || cls.contains("chatactivity") ||
            cls.contains("conversationlist") || cls.contains("callhistory") ||
            labels.any { it in CHAT_LABELS || it.startsWith("nhap tin nhan ") }
        if (chat) return CallDetectionResult(false, true, false, CallType.VOICE, "", "chat", chatScreen = true)

        if (labels.any { HISTORY_BUBBLE.matches(it) }) {
            return CallDetectionResult(false, true, false, CallType.VOICE, "", "history", chatScreen = true)
        }
        val type = classifyCallType(cleanedTexts, className)
        val text = labels.joinToString(" | ")
        if (ENDED_PATTERNS.any { hasWordPhrase(text, it) }) {
            return CallDetectionResult(false, true, false, type, "", "ended_label")
        }
        val callWindow = CALL_ACTIVITY_CLASS_HINTS.any { cls.contains(it) }
        val controls = CONTROLS.count { group -> labels.any { it in group } }
        val hasAnswer = labels.any { it in ANSWER }
        val incoming = hasAnswer || labels.any { value ->
            value in INCOMING || INCOMING.any { value.startsWith("$it tu ") || value.startsWith("$it from ") }
        }
        val timer = cleanedTexts.any { PURE_TIMER_REGEX.matches(it) && it.any { c -> c in '1'..'9' } }
        val firstSeconds = cleanedTexts.any { it.startsWith("00:") && PURE_TIMER_REGEX.matches(it) && it != "00:00" }
        val waiting = labels.any { it in WAITING || it.startsWith("dang goi ") || it.startsWith("calling ") }
        val outgoing = labels.any { it == "cuoc goi di" || it == "outgoing call" }
        val connectedIncoming = incoming && (timer || labels.any { it in CONTROLS[1] || it in CONTROLS[2] })
        if (hasAnswer || (waiting && !firstSeconds) || (outgoing && !timer) || (incoming && !connectedIncoming)) {
            return CallDetectionResult(false, false, true, type, extractBestCaller(cleanedTexts),
                "ringing", incoming = incoming)
        }
        val active = connectedIncoming || controls >= 2 ||
            (timer && (controls > 0 || callWindow || outgoing)) ||
            (callWindow && isInCommunicationMode && labels.any { it in CONTROLS[0] } &&
                CALL_PATTERNS.any { hasWordPhrase(text, it) })
        return CallDetectionResult(active, false, false, type, if (active) extractBestCaller(cleanedTexts) else "",
            if (active) "connected" else "no_call_evidence", incoming = incoming, hasTimer = if (active) timer else firstSeconds)
    }

    fun extractBestCaller(visibleTexts: List<String>): String {
        // First pass: structured patterns like "Cuộc gọi video với Con Trai"
        for (txt in visibleTexts) {
            val extracted = callerFromTitle(txt, isCallWindow = false)
            if (extracted.isNotEmpty()) return extracted
        }

        // Second pass: clean standalone name text inside the active call window
        val candidates = visibleTexts.mapNotNull { raw ->
            val trimmed = TRAILING_TIMER_REGEX.replace(
                Normalizer.normalize(raw, Normalizer.Form.NFC).trim(),
                ""
            ).trim(' ', '.', '…')
            if (trimmed.length !in 2..60) return@mapNotNull null
            if (PURE_TIMER_REGEX.matches(trimmed)) return@mapNotNull null
            if (trimmed.endsWith("%")) return@mapNotNull null
            val p = plain(trimmed)
            if (p.isEmpty()) return@mapNotNull null
            if (p in TRANSIENT_TITLES_PLAIN || p in CONTROL_BUTTON_LABELS || p in INCOMING ||
                p in ANSWER || p in WAITING || CONTROLS.any { p in it } || isSpeakerButtonLabel(trimmed)
            ) return@mapNotNull null
            if (NON_CALL_UI_PATTERNS.any { hasWordPhrase(p, it) }) return@mapNotNull null
            if (ENDED_PATTERNS.any { hasWordPhrase(p, it) }) return@mapNotNull null
            if (CALL_PATTERNS.any { p == it }) return@mapNotNull null
            // Skip pure numbers / phone battery / clock times like "09:42"
            if (trimmed.all { it.isDigit() || it == ':' || it == ' ' }) return@mapNotNull null
            trimmed
        }

        return candidates.firstOrNull() ?: ""
    }

    fun sanitizeCallerForFilename(caller: String?): String {
        val norm = Normalizer.normalize(caller ?: "", Normalizer.Form.NFC)
        val noInvalid = INVALID_FILENAME_REGEX.replace(norm, " ")
        val noFormat = buildString(noInvalid.length) {
            for (ch in noInvalid) {
                if (Character.getType(ch) != Character.FORMAT.toInt()) {
                    append(ch)
                }
            }
        }
        val cleaned = MULTISPACE_REGEX.replace(noFormat, " ")
            .trim(' ', '.')
        // Reserve room for the date, collision suffix and sidecar on 255-byte filesystems.
        var end = 0
        var bytes = 0
        while (end < cleaned.length && end < 80) {
            val cp = cleaned.codePointAt(end)
            bytes += when {
                cp < 128 -> 1
                cp < 2048 -> 2
                cp < 65536 -> 3
                else -> 4
            }
            if (bytes > 180) break
            end += Character.charCount(cp)
        }
        return cleaned.substring(0, end).trimEnd(' ', '.').ifEmpty { "Zalo" }
    }

    fun recordingName(caller: String, automatic: Boolean, segment: Int = 1): String {
        val base = caller.trim().ifBlank { if (automatic) "Cuộc gọi Zalo" else "Ghi âm trực tiếp" }
        return when {
            segment <= 1 -> base
            segment == 2 -> "$base (ghi tiếp)"
            else -> "$base (ghi tiếp ${segment - 1})"
        }
    }

    private val oldSegment = Regex("""^(.+) \(Phần ([1-9]\d*)\)$""")

    fun displayName(caller: String): String {
        val match = oldSegment.matchEntire(caller) ?: return caller
        val segment = match.groupValues[2].toIntOrNull() ?: return caller
        return recordingName(match.groupValues[1], true, segment)
    }

    // Sidecars use local wall time. Subtract a calendar day even across New Year or DST.
    fun formatRecordingTime(startedAt: String, nowMs: Long = System.currentTimeMillis()): String {
        val iso = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply { isLenient = false }
        val date = runCatching { iso.parse(startedAt) }.getOrNull() ?: return startedAt
        val now = Calendar.getInstance(Locale.ROOT).apply { timeInMillis = nowMs }
        val start = Calendar.getInstance(Locale.ROOT).apply { time = date }
        fun sameDay() = now.get(Calendar.YEAR) == start.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == start.get(Calendar.DAY_OF_YEAR)
        val sameYear = now.get(Calendar.YEAR) == start.get(Calendar.YEAR)
        val today = sameDay()
        now.add(Calendar.DAY_OF_MONTH, -1)
        val pattern = when {
            today -> "'Hôm nay,' HH:mm"
            sameDay() -> "'Hôm qua,' HH:mm"
            sameYear -> "dd/MM, HH:mm"
            else -> "dd/MM/yyyy, HH:mm"
        }
        return SimpleDateFormat(pattern, Locale.ROOT).format(date)
    }

    fun buildRecordingStem(caller: String?, epochMs: Long): String {
        val safeName = sanitizeCallerForFilename(caller)
        val fmt = SimpleDateFormat("HH'h'mm'm'ss's' - dd-MM-yyyy", Locale.ROOT)
        return "$safeName - ${fmt.format(Date(epochMs))}"
    }

    fun formatDuration(seconds: Double): String {
        val total = seconds.roundToInt().coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) {
            String.format(Locale.ROOT, "%02d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.ROOT, "%02d:%02d", m, s)
        }
    }

    fun formatTimerHms(seconds: Long): String {
        val total = seconds.coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return String.format(Locale.ROOT, "%02d:%02d:%02d", h, m, s)
    }

    fun isBetterCallerName(current: String, candidate: String): Boolean {
        val c = candidate.trim()
        if (c.isEmpty()) return false
        val p = plain(c)
        if (p == "zalo" || p == "nguoi goi" || p == "cuoc goi" || p in TRANSIENT_TITLES_PLAIN) return false
        val curPlain = plain(current)
        return current.isBlank() || curPlain == "zalo" || curPlain.startsWith("cuoc goi")
    }
}
