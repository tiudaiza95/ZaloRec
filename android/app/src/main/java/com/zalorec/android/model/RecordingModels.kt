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

enum class CallDirection(val wireValue: String) {
    INCOMING("incoming"), OUTGOING("outgoing"), MANUAL("manual");

    companion object {
        fun fromWire(value: String?) = entries.firstOrNull { it.wireValue == value }
    }
}

enum class AudioSourceOption(val wireValue: String, val labelVi: String) {
    AUTO("auto", "Mặc định (Nhận diện giọng nói)"),
    UNPROCESSED("unprocessed", "Micro thô (Thử cho Samsung)"),
    MIC("mic", "Micro chuẩn"),
    VOICE_COMMUNICATION("voice_comm", "Đàm thoại VoIP"),
    CAMCORDER("camcorder", "Micro quay phim");

    companion object {
        fun fromWire(value: String?): AudioSourceOption =
            entries.firstOrNull { it.wireValue.equals(value?.trim(), ignoreCase = true) } ?: AUTO
    }
}

enum class LibraryFilter {
    ALL,
    VIDEO,
    VOICE,
    FAVORITE
}

data class RecordingItem(
    val file: File,
    val fileName: String,
    val callerName: String,
    val callType: CallType,
    val startedAt: String,
    val durationSec: Double,
    val sizeBytes: Long,
    val favorite: Boolean,
    val silentWarning: Boolean = false,
    val callDirection: CallDirection? = null
) {
    val callLabel: String
        get() = when (callDirection) {
            CallDirection.INCOMING -> if (callType.isVideo) "Video đến" else "Gọi đến"
            CallDirection.OUTGOING -> if (callType.isVideo) "Video đi" else "Gọi đi"
            CallDirection.MANUAL -> "Ghi âm tay"
            null -> if (callType == CallType.VIDEO) "Gọi video" else callType.labelVi
        }
}

data class CallDetectionResult(
    val isActiveCall: Boolean,
    val isEndedSignal: Boolean,
    val isRingingOnly: Boolean,
    val callType: CallType,
    val callerName: String,
    val reason: String,
    val chatScreen: Boolean = false,
    val incoming: Boolean = false,
    val hasTimer: Boolean = false
)
