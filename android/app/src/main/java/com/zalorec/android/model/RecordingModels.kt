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
    val silentWarning: Boolean = false
)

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
