package com.zalorec.android.util

import com.zalorec.android.model.CallDetectionResult
import com.zalorec.android.model.CallType
import java.text.Normalizer
import java.text.SimpleDateFormat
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
        "(?:cuộc gọi(?: video nhóm| đến| đi| video| thoại| nhóm)?" +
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
        "cuoc goi ket thuc", "da ket thuc", "ket thuc cuoc goi",
        "call ended", "call finished", "khong tra loi", "khong bat may", "may ban"
    )

    private val NON_CALL_UI_PATTERNS = listOf(
        "tin nhan", "cai dat", "settings", "photo viewer", "image viewer", "file picker",
        "danh ba", "lich su", "lich su cuoc goi", "call history", "nhap tin nhan",
        "chia se tep", "chia se anh", "chia se tin nhan", "chia se lien ket", "chia se vi tri",
        "trang ca nhan", "thong tin", "dang nhap", "login", "kham pha", "nhat ky",
        "nhom chat", "group chat", "tim kiem"
    )

    private val RINGING_ONLY_LABELS = listOf(
        "cuoc goi den", "incoming call", "dang do chuong", "ringing", "vuot de tra loi",
        "cham de tra loi", "dang goi...", "dang ket noi", "cho phan hoi", "connecting"
    )

    private val CONTROL_BUTTON_LABELS = setOf(
        "ket thuc", "tat may", "end call", "hang up", "gac may",
        "loa ngoai", "loa", "speaker", "loa trong",
        "tat tieng", "bat tieng", "tat mic", "bat mic", "mic", "mute", "unmute", "micro",
        "camera", "bat camera", "tat camera", "lat camera", "doi camera", "switch camera",
        "tra loi", "nghe may", "chap nhan", "answer", "accept",
        "tu choi", "decline", "reject",
        "thu nho", "minimize", "them nguoi", "add", "hieu ung", "effects", "bo loc",
        "chia se man hinh", "dung chia se", "bluetooth", "tai nghe", "gui tin nhan"
    )

    private val ACTIVE_CALL_CONTROL_KEYWORDS = listOf(
        "ket thuc", "tat may", "end call", "gac may", "hang up",
        "loa ngoai", "speaker",
        "tat tieng", "bat tieng", "tat mic", "bat mic", "mute", "unmute",
        "lat camera", "doi camera", "tat camera", "bat camera"
    )

    private val CALL_ACTIVITY_CLASS_HINTS = listOf(
        "call", "voip", "zavi", "rtc", "meeting", "videocall", "audiocall", "incall"
    )

    fun plain(text: String?): String {
        if (text.isNullOrBlank()) return ""
        val lower = text.lowercase(Locale.ROOT).replace('đ', 'd').replace('Đ', 'd')
        val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD)
        return DIACRITICS_REGEX.replace(decomposed, "").trim()
    }

    private fun hasWordPhrase(plainText: String, phrase: String): Boolean {
        val pattern = Regex("(?<!\\w)${Regex.escape(phrase)}(?!\\w)")
        return pattern.containsMatchIn(plainText)
    }

    fun looksLikeCallTitle(title: String?): Boolean {
        val s = plain(title)
        if (s.isEmpty()) return false
        if (NON_CALL_UI_PATTERNS.any { hasWordPhrase(s, it) }) return false
        if (ENDED_PATTERNS.any { hasWordPhrase(s, it) }) return false
        return CALL_PATTERNS.any { hasWordPhrase(s, it) }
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
        if (plainCandidate in CONTROL_BUTTON_LABELS) return ""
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
        isInCommunicationMode: Boolean
    ): CallDetectionResult {
        val pkg = packageName.lowercase(Locale.ROOT)
        if (!pkg.contains("zalo") && !pkg.contains("zavi")) {
            return CallDetectionResult(false, false, false, CallType.VOICE, "", "not_zalo")
        }

        val cleanedTexts = visibleTexts
            .map { Normalizer.normalize(it, Normalizer.Form.NFC).trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        val plainTexts = cleanedTexts.map { plain(it) }
        val combinedPlain = plainTexts.joinToString(" | ")
        val clsLower = className.lowercase(Locale.ROOT)
        val isCallActivityClass = CALL_ACTIVITY_CLASS_HINTS.any { clsLower.contains(it) }

        val callType = classifyCallType(cleanedTexts, className)
        val hasEnded = ENDED_PATTERNS.any { hasWordPhrase(combinedPlain, it) }
        if (hasEnded) {
            return CallDetectionResult(
                isActiveCall = false,
                isEndedSignal = true,
                isRingingOnly = false,
                callType = callType,
                callerName = extractBestCaller(cleanedTexts),
                reason = "ended_label"
            )
        }

        val distinctControls = ACTIVE_CALL_CONTROL_KEYWORDS.count { kw ->
            plainTexts.any { txt -> hasWordPhrase(txt, kw) }
        }
        val hasAnswerOrDecline = listOf("tra loi", "nghe may", "tu choi", "answer", "decline").any { kw ->
            plainTexts.any { hasWordPhrase(it, kw) }
        }
        val hasTimer = cleanedTexts.any { PURE_TIMER_REGEX.matches(it) }
        val hasCallLabel = plainTexts.any { p -> CALL_PATTERNS.any { hasWordPhrase(p, it) } }
        val isNonCallScreen = plainTexts.any { p -> NON_CALL_UI_PATTERNS.any { hasWordPhrase(p, it) } }

        if (isNonCallScreen && !isCallActivityClass && distinctControls < 2) {
            return CallDetectionResult(false, false, false, CallType.VOICE, "", "non_call_ui")
        }

        // Ringing / connecting state before call is actually answered (skip ringtone audio!)
        val isRingingSignal = plainTexts.any { p ->
            RINGING_ONLY_LABELS.any { hasWordPhrase(p, it) } || p == "dang goi" || p == "calling"
        }
        if ((hasAnswerOrDecline || isRingingSignal) && !hasTimer) {
            return CallDetectionResult(
                isActiveCall = false,
                isEndedSignal = false,
                isRingingOnly = true,
                callType = callType,
                callerName = extractBestCaller(cleanedTexts),
                reason = "ringing_not_answered"
            )
        }

        val activeReasons = mutableListOf<String>()
        if (distinctControls >= 2) activeReasons += "controls($distinctControls)"
        if (isCallActivityClass && (distinctControls >= 1 || hasTimer || hasCallLabel || isInCommunicationMode)) {
            activeReasons += "call_activity"
        }
        if (hasTimer && (distinctControls >= 1 || hasCallLabel || isInCommunicationMode)) {
            activeReasons += "call_timer"
        }
        if (hasCallLabel && isInCommunicationMode) {
            activeReasons += "call_label+comm_mode"
        }

        val isActive = activeReasons.isNotEmpty()
        val caller = if (isActive) extractBestCaller(cleanedTexts) else ""
        return CallDetectionResult(
            isActiveCall = isActive,
            isEndedSignal = false,
            isRingingOnly = false,
            callType = callType,
            callerName = caller,
            reason = if (isActive) activeReasons.joinToString("+") else "no_call_evidence"
        )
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
            if (p in TRANSIENT_TITLES_PLAIN || p in CONTROL_BUTTON_LABELS) return@mapNotNull null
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
        return MULTISPACE_REGEX.replace(noFormat, " ")
            .trim(' ', '.')
            .take(80)
            .trimEnd(' ', '.')
            .ifEmpty { "Zalo" }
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
        if (current.isBlank() || curPlain == "zalo" || curPlain.startsWith("cuoc goi")) return true
        return c.length > current.length && curPlain == "zalo"
    }
}
