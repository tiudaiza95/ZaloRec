package com.zalorec.android.model

import java.io.File

enum class CallType(val wireValue: String, val labelVi: String) {
    VOICE("voice", "Cuộc gọi thoại"),
    VIDEO("video", "Cuộc gọi video"),
    GROUP_VIDEO("group_video", "Video nhóm"),
    MANUAL("manual", "Ghi thủ công");

    val isVideo: Boolean
        get() = this == VIDEO || this == GROUP_VIDEO

    companion object {
        fun fromWire(value: String?): CallType {
            return entries.firstOrNull { it.wireValue.equals(value?.trim(), ignoreCase = true) } ?: VOICE
        }
    }
}

enum class AudioSourcePref(val key: String, val labelVi: String, val descVi: String) {
    AUTO_OPTIMAL(
        "auto",
        "Tự động tối ưu (Khuyên dùng)",
        "Tự chọn nguồn thu phù hợp theo loa ngoài hoặc tai nghe."
    ),
    VOICE_RECOGNITION(
        "voice_recognition",
        "Nhận diện giọng nói",
        "Ít bị lọc mất tiếng loa ngoài, thu tốt cả 2 chiều trên nhiều máy."
    ),
    VOICE_COMMUNICATION(
        "voice_communication",
        "Đàm thoại (Voice Communication)",
        "Tối ưu đường thoại VoIP, hợp khi nghe gần tai hoặc tai nghe."
    ),
    MIC(
        "mic",
        "Micro chuẩn (Standard Mic)",
        "Thu trực tiếp từ micro chính không qua bộ lọc đàm thoại."
    );

    companion object {
        fun fromKey(key: String?): AudioSourcePref {
            return entries.firstOrNull { it.key == key } ?: AUTO_OPTIMAL
        }
    }
}

enum class LibraryFilter {
    ALL,
    VIDEO,
    VOICE,
    FAVORITE
}

data class TimestampMark(
    val timeSec: Double,
    val label: String
)

data class RecordingItem(
    val file: File,
    val fileName: String,
    val callerName: String,
    val callType: CallType,
    val startedAt: String,
    val endedAt: String,
    val durationSec: Double,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val favorite: Boolean,
    val note: String,
    val summary: String,
    val transcription: String,
    val timestamps: List<TimestampMark>,
    val audioSourceUsed: String = "",
    val silentWarning: Boolean = false
) {
    val hasAi: Boolean
        get() = summary.isNotBlank() || transcription.isNotBlank()
}

data class CallDetectionResult(
    val isActiveCall: Boolean,
    val isEndedSignal: Boolean,
    val isRingingOnly: Boolean,
    val callType: CallType,
    val callerName: String,
    val reason: String
)
