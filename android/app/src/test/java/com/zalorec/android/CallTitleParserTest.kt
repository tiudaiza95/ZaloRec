package com.zalorec.android

import com.zalorec.android.model.CallType
import com.zalorec.android.util.CallTitleParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallTitleParserTest {

    @Test
    fun plainStripsVietnameseDiacritics() {
        assertEquals("cuoc goi video nhom dang dien ra", CallTitleParser.plain("Cuộc gọi video nhóm đang diễn ra"))
        assertEquals("nguyen van a", CallTitleParser.plain("Nguyễn Văn A"))
    }

    @Test
    fun callerFromTitleExtractsCallerAndRejectsTransientOrChatUi() {
        assertEquals("Con Gái Út", CallTitleParser.callerFromTitle("Cuộc gọi video với Con Gái Út - 01:25"))
        assertEquals("Bác Ba", CallTitleParser.callerFromTitle("Cuộc gọi thoại - Bác Ba"))
        assertEquals("", CallTitleParser.callerFromTitle("Đang kết nối..."))
        assertEquals("", CallTitleParser.callerFromTitle("00:45"))
        assertEquals("", CallTitleParser.callerFromTitle("Chia sẻ tệp"))
    }

    @Test
    fun analyzeZaloScreenDetectsActiveVoiceCallAndCaller() {
        val result = CallTitleParser.analyzeZaloScreen(
            packageName = "com.zing.zalo",
            className = "com.zing.zalo.call.InCallActivity",
            visibleTexts = listOf("Con Trai", "01:12", "Loa ngoài", "Tắt tiếng", "Kết thúc"),
            isInCommunicationMode = true
        )
        assertTrue(result.isActiveCall)
        assertFalse(result.isRingingOnly)
        assertFalse(result.isEndedSignal)
        assertEquals(CallType.VOICE, result.callType)
        assertEquals("Con Trai", result.callerName)
    }

    @Test
    fun analyzeZaloScreenDetectsVideoAndGroupVideoCalls() {
        val videoRes = CallTitleParser.analyzeZaloScreen(
            packageName = "com.zing.zalo",
            className = "com.zing.zalo.call.VideoCallActivity",
            visibleTexts = listOf("Mẹ Yêu", "00:25", "Lật camera", "Tắt camera", "Kết thúc"),
            isInCommunicationMode = true
        )
        assertTrue(videoRes.isActiveCall)
        assertEquals(CallType.VIDEO, videoRes.callType)
        assertEquals("Mẹ Yêu", videoRes.callerName)

        val groupRes = CallTitleParser.analyzeZaloScreen(
            packageName = "com.zing.zalo",
            className = "com.zing.zalo.call.GroupCallActivity",
            visibleTexts = listOf("Cuộc gọi video nhóm", "Gia đình", "02:10", "Tắt mic", "Kết thúc"),
            isInCommunicationMode = true
        )
        assertTrue(groupRes.isActiveCall)
        assertEquals(CallType.GROUP_VIDEO, groupRes.callType)
    }

    @Test
    fun analyzeZaloScreenIgnoresNormalChatAndEndedSignals() {
        val chatRes = CallTitleParser.analyzeZaloScreen(
            packageName = "com.zing.zalo",
            className = "com.zing.zalo.ui.ChatActivity",
            visibleTexts = listOf("Tin nhắn", "Con Trai", "Nhập tin nhắn"),
            isInCommunicationMode = false
        )
        assertFalse(chatRes.isActiveCall)

        val endedRes = CallTitleParser.analyzeZaloScreen(
            packageName = "com.zing.zalo",
            className = "com.zing.zalo.call.InCallActivity",
            visibleTexts = listOf("Con Trai", "Cuộc gọi kết thúc"),
            isInCommunicationMode = false
        )
        assertFalse(endedRes.isActiveCall)
        assertTrue(endedRes.isEndedSignal)
    }

    @Test
    fun analyzeZaloScreenRecognizesIncomingAndOutgoingRingingBeforeAnswer() {
        val ringRes = CallTitleParser.analyzeZaloScreen(
            packageName = "com.zing.zalo",
            className = "com.zing.zalo.ui.IncomingCallScreen",
            visibleTexts = listOf("Cuộc gọi đến", "Bác Năm", "Trả lời", "Từ chối"),
            isInCommunicationMode = false
        )
        assertFalse(ringRes.isActiveCall)
        assertTrue(ringRes.isRingingOnly)
        assertEquals("Bác Năm", ringRes.callerName)

        val outgoingRingRes = CallTitleParser.analyzeZaloScreen(
            packageName = "com.zing.zalo",
            className = "com.zing.zalo.call.InCallActivity",
            visibleTexts = listOf("Con Trai", "Đang đổ chuông", "Loa ngoài", "Tắt mic", "Kết thúc"),
            isInCommunicationMode = true
        )
        assertFalse(outgoingRingRes.isActiveCall)
        assertTrue(outgoingRingRes.isRingingOnly)
        assertEquals("Con Trai", outgoingRingRes.callerName)
    }

    @Test
    fun sanitizeAndStemProduceValidSafeFilename() {
        val stem = CallTitleParser.buildRecordingStem("Bố/Mẹ: *Cần? Nhắc", 1_700_000_000_000L)
        assertFalse(stem.contains("/"))
        assertFalse(stem.contains(":"))
        assertFalse(stem.contains("?"))
        assertTrue(stem.startsWith("Bố Mẹ Cần Nhắc - "))
    }
}
