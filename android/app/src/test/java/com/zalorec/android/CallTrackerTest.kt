package com.zalorec.android

import android.media.MediaRecorder.AudioSource
import com.zalorec.android.model.CallDetectionResult
import com.zalorec.android.model.CallType
import com.zalorec.android.service.ExternalMic
import com.zalorec.android.util.*
import org.junit.Assert.*
import org.junit.Test

class CallTrackerTest {
    private val tracker = CallTracker()
    private fun parse(vararg text: String, cls: String = "InCallActivity", editor: Boolean = false) =
        CallTitleParser.analyzeZaloScreen("com.zing.zalo", cls, text.toList(), true, editor)

    private val ringing = parse("Cuộc gọi video đến", "Lan", "Trả lời", "Từ chối")
    private val answered = parse("Zalo", "Cuộc gọi đến", "00:01")
    private val outgoing = parse("Minh", "Đang gọi...", "Tắt mic", "Loa ngoài", "Kết thúc")

    private fun tick(ui: CallDetectionResult?, now: Long = 0, mic: Boolean = false,
        play: Boolean = false, screen: Boolean = true, locked: Boolean = false,
        recording: Boolean = false) = tracker.update(now, ui, screen, locked, play, mic, true, recording)

    @Test fun chatHistoryWinsOverCallClassControlsAndStuckAudio() {
        for (bubble in listOf("Cuộc gọi đi 00:15", "Cuộc gọi đến 00:20", "Cuộc gọi thoại",
            "Cuộc gọi video", "Cuộc gọi nhỡ")) {
            tick(answered)
            val chat = parse("Tin nhắn", bubble, "Loa ngoài", "Tắt mic", "00:15")
            assertTrue(chat.chatScreen)
            assertFalse(chat.isActiveCall)
            assertFalse(chat.isRingingOnly)
            assertEquals("", chat.callerName)
            val s = tick(chat, 900, true, true, recording = true)
            assertEquals(OngoingDecision.STOP_IMMEDIATELY, tracker.ongoing(900, s))
            assertFalse(tracker.canStart(tick(null, 1800, true, true), false))
            assertFalse(tracker.watching)
        }
    }

    @Test fun emptyEditorAndConversationListOverrideLabels() {
        assertTrue(parse("Tắt tiếng", "Kết thúc", editor = true).chatScreen)
        for (label in listOf("Nhắn tin", "Nhập tin nhắn…", "Danh sách hội thoại", "Chats", "Danh bạ")) {
            assertTrue(parse("Cuộc gọi đến", "00:20", label).chatScreen)
        }
    }

    @Test fun noCallFromHistoryOrCommAlone() {
        for (bubble in listOf("Cuộc gọi đi 00:15", "Cuộc gọi đến 00:20", "Cuộc gọi thoại",
            "Cuộc gọi video", "Cuộc gọi nhỡ", "Tin nhắn", "Zalo")) {
            assertFalse(parse(bubble, cls = "FrameLayout").isActiveCall)
            assertFalse(parse(bubble).isActiveCall)
        }
        assertFalse(parse("00:12", cls = "FrameLayout").isActiveCall)
        assertFalse(tracker.canStart(tick(null, mic = true, play = true), false))
    }

    @Test fun homeNoWindowStopsInThreePollsDespiteStuckCommMode() {
        tick(answered)
        val period = CallLifecyclePolicy.WATCHDOG_MS
        for (i in 1..3) {
            val now = period * i
            val s = tick(null, now, recording = true)
            assertFalse(s.hasActiveCallUi)
            assertTrue(s.inCommMode)
            assertEquals(if (i == 3) OngoingDecision.STOP_GRACE_EXPIRED
                else OngoingDecision.KEEP_RECORDING, tracker.ongoing(now, s))
        }
        assertTrue(period * 3 <= 3000)
    }

    @Test fun lockedStaleUiAloneCannotKeepCallAlive() {
        tick(answered)
        val s = tick(answered, 500, screen = false, recording = true)
        assertFalse(s.hasActiveCallUi)
        assertEquals(OngoingDecision.KEEP_RECORDING, tracker.ongoing(500, s))
        assertEquals(OngoingDecision.STOP_GRACE_EXPIRED, tracker.ongoing(2300, s))
    }

    @Test fun briefLossDoesNotCarryAcrossRecovery() {
        tick(answered)
        tracker.ongoing(100, tick(null, 100, recording = true))
        tracker.ongoing(1500, tick(null, 1500, play = true, recording = true))
        assertEquals(OngoingDecision.KEEP_RECORDING,
            tracker.ongoing(2300, tick(null, 2300, recording = true)))
    }

    @Test fun incomingAnswerRetainsNameAndTypeEvenAfterGenericHeader() {
        assertFalse(tracker.canStart(tick(ringing, play = true), false))
        assertTrue(ringing.incoming)
        assertTrue(ringing.isRingingOnly)
        assertEquals("Lan", tracker.caller)
        val s = tick(answered, 1000)
        assertTrue(s.hasActiveCallUi)
        assertFalse(s.isRingingOnlyUi)
        assertTrue(tracker.canStart(s, false))
        assertEquals("Lan", tracker.caller)
        assertEquals(CallType.VIDEO, tracker.type)
    }

    @Test fun incomingControlWithoutTimerCanConfirmAnswer() {
        for (title in listOf("Cuộc gọi đến", "Incoming call", "Cuộc gọi thoại đến", "Cuộc gọi video đến")) {
            assertTrue(parse(title).isRingingOnly)
            for (control in listOf("Tắt tiếng", "Loa ngoài", "Mute", "Speaker", "00:01")) {
                val ui = parse(title, control, cls = "FrameLayout")
                assertTrue(ui.isActiveCall)
                assertFalse(ui.isRingingOnly)
            }
            assertTrue(parse(title, "Trả lời", "00:01", "Tắt tiếng").isRingingOnly)
        }
    }

    @Test fun incomingProximityReleasesStaleRingOnlyOnExternalMic() {
        tick(ringing)
        assertFalse(tracker.canStart(tick(ringing, 500, play = true, screen = false), false))
        val s = tick(ringing, 1000, mic = true, screen = false)
        assertFalse(s.isRingingOnlyUi)
        assertTrue(tracker.canStart(s, false))
        assertEquals("Lan", tracker.caller)
        assertTrue(tracker.canStart(tick(null, 1900, mic = true, screen = false), false))
    }

    @Test fun staleIncomingRingAndMicFlickerKeepInspectionButRequireAnswerAgain() {
        tick(ringing)
        assertTrue(tracker.canStart(tick(ringing, 500, mic = true, screen = false), false))
        val gap = tick(ringing, 600, screen = false)
        assertFalse(tracker.canStart(gap, false))
        assertTrue(CallLifecyclePolicy.canWaitForStart(gap, false, 390, pendingIncoming = true))
        assertFalse(CallLifecyclePolicy.canWaitForStart(gap, false, 450, pendingIncoming = true))
        assertTrue(tracker.canStart(tick(ringing, 1000, mic = true, screen = false), false))
        assertFalse(CallLifecyclePolicy.canWaitForStart(tick(parse("Tin nhắn"), 1100), false, 0, true))
    }

    @Test fun keyguardAndHeadsUpAnswerWithoutNewZaloWindow() {
        for (locked in listOf(true, false)) {
            tracker.reset()
            tick(ringing)
            val s = tick(null, 1600, mic = true, locked = locked)
            assertTrue(tracker.canStart(s, false))
            assertFalse(tracker.canStart(s, true))
            assertEquals("Lan", tracker.caller)
        }
    }

    @Test fun abandonedIncomingDoesNotSeedUnrelatedVoip() {
        tick(ringing)
        assertFalse(tracker.canStart(tick(null, 46_000, mic = true), false))
        assertEquals("", tracker.caller)
    }

    @Test fun outgoingRingCannotBeReleasedByMicOrScreenOff() {
        for (label in listOf("Đang gọi...", "Đang đổ chuông…", "Calling", "Ringing", "Đang kết nối")) {
            val ui = parse(label, "Tắt tiếng", "Loa ngoài", "Kết thúc")
            assertTrue(ui.isRingingOnly)
            assertFalse(tracker.canStart(tick(ui, mic = true, play = true, screen = false), false))
            assertFalse(tracker.canStart(tick(null, 1000, mic = true, play = true, screen = false), false))
        }
    }

    @Test fun outgoingConnectsOnTimerOrConfirmedAudioAfterRing() {
        tick(outgoing)
        val controls = parse("Tắt mic", "Loa ngoài", "Kết thúc")
        assertFalse(tracker.canStart(tick(controls, 200), false))
        assertTrue(tracker.canStart(tick(controls, 400, mic = true), false))
        assertEquals("Minh", tracker.caller)
        tracker.reset()
        tick(outgoing)
        assertTrue(tracker.canStart(tick(parse("00:01", "Kết thúc"), 900), false))
    }

    @Test fun rejectBusyAndCancelInvalidateDelayedStart() {
        for (label in listOf("Không bắt máy", "Máy bận", "Đã hủy", "Không trả lời", "Call ended",
            "Cuộc gọi nhỡ", "Đã từ chối", "Busy", "No answer")) {
            tick(outgoing)
            val ended = tick(parse(label), 200, true, true)
            assertTrue(ended.hasEndedUiSignal)
            assertFalse(tracker.canStart(ended, false))
            assertFalse(tracker.canStart(tick(null, 1100, true, true), false))
            assertEquals("", tracker.caller)
        }
        tick(answered)
        assertFalse(tracker.canStart(tick(parse("Tin nhắn"), 900, true, true), false))
    }

    @Test fun sameSourceRecorderRequiresDifferentKnownSession() {
        val voice = AudioSource.VOICE_COMMUNICATION
        assertFalse(ExternalMic.matches(voice, 12, voice, 12, false))
        assertFalse(ExternalMic.matches(voice, 0, voice, 12, false))
        assertFalse(ExternalMic.matches(voice, 12, voice, 0, false))
        assertTrue(ExternalMic.matches(voice, 14, voice, 12, false))
        assertFalse(ExternalMic.matches(voice, 14, voice, 12, true))
        assertTrue(ExternalMic.matches(voice, 0, AudioSource.MIC, 0, false))
        assertFalse(ExternalMic.matches(AudioSource.MIC, 14, voice, 12, false))
    }

    @Test fun blockedForegroundRoutesAutomaticOnly() {
        assertEquals(BlockedAction.ACCESSIBILITY, CallLifecyclePolicy.blockedAction(true, true))
        assertEquals(BlockedAction.PROMPT, CallLifecyclePolicy.blockedAction(true, false))
        assertEquals(BlockedAction.SHOW_ERROR, CallLifecyclePolicy.blockedAction(false, true))
    }

    @Test fun standbyDoesNotImplyReadinessOnAndroid14To16() {
        for (sdk in 34..36) {
            assertTrue(CallLifecyclePolicy.needsAccessibility(sdk, false))
            assertFalse(CallLifecyclePolicy.needsAccessibility(sdk, true))
        }
        assertFalse(CallLifecyclePolicy.needsAccessibility(33, false))
    }

    @Test fun timerOnlyOnRescannedRootNeedsPriorCallWindow() {
        val first = parse("00:01", cls = "android.widget.FrameLayout")
        assertFalse(tracker.canStart(tick(first), false))
        tick(outgoing)
        assertTrue(tracker.canStart(tick(first, 900), false))
        assertTrue(tracker.canStart(tick(first, 1800), false))
    }

    @Test fun outgoingClockAndHangupButtonCannotConfirmAnswer() {
        val ring = parse("Đang đổ chuông", "09:42", "Loa ngoài", "Kết thúc")
        assertTrue(ring.isRingingOnly)
        assertFalse(ring.isActiveCall)
        assertFalse(parse("Kết thúc").isActiveCall)
    }

    @Test fun newCallerIsNotNamedAfterPreviousCall() {
        tick(ringing)
        tick(answered, 1000)
        tick(parse("Cuộc gọi kết thúc"), 1500, true, true, recording = true)
        tick(outgoing, 2000)
        assertEquals("Minh", tracker.caller)
        assertEquals(CallType.VOICE, tracker.type)
    }
}
