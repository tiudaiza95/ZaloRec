package com.zalorec.android

import com.zalorec.android.data.RecordingRepository
import com.zalorec.android.model.CallDirection
import com.zalorec.android.model.CallType
import com.zalorec.android.util.CallTitleParser
import com.zalorec.android.util.CallTracker
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.text.SimpleDateFormat
import java.util.Locale

class RecordingDisplayTest {
    @get:Rule val temp = TemporaryFolder()

    private fun time(text: String) =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).parse(text)!!.time

    @Test fun localCalendarDatesIncludeYesterdayAcrossNewYear() {
        val now = time("2026-12-15 01:24:00")
        fun label(date: String) = CallTitleParser.formatRecordingTime("$date 01:23:14", now)
        assertEquals("Hôm nay, 01:23", label("2026-12-15"))
        assertEquals("Hôm qua, 01:23", label("2026-12-14"))
        assertEquals("01/02, 01:23", label("2026-02-01"))
        assertEquals("31/12/2025, 01:23", label("2025-12-31"))
        assertEquals("Hôm qua, 23:59", CallTitleParser.formatRecordingTime(
            "2025-12-31 23:59:59", time("2026-01-01 00:00:00")))
        assertEquals("unknown", CallTitleParser.formatRecordingTime("unknown", now))
    }

    @Test fun firstAndContinuationNamesPreserveFilenameClock() {
        assertEquals("Thịnh", CallTitleParser.recordingName(" Thịnh ", true))
        assertEquals("Cuộc gọi Zalo", CallTitleParser.recordingName("", true))
        assertEquals("Ghi âm trực tiếp", CallTitleParser.recordingName(" ", false))
        val next = CallTitleParser.recordingName("Thịnh", true, 2)
        assertEquals("Thịnh (ghi tiếp)", next)
        assertEquals("Thịnh (ghi tiếp 2)", CallTitleParser.recordingName("Thịnh", true, 3))
        val file = RecordingRepository(temp.root).uniqueAudioFile(next, time("2026-12-15 01:23:14"))
        assertEquals("Thịnh (ghi tiếp) - 01h23m14s - 15-12-2026.m4a", file.name)
    }

    @Test fun labelsAndWarningSurviveSaveRenameAndStar() {
        val repo = RecordingRepository(temp.root)
        fun check(type: CallType, direction: CallDirection, label: String) {
            val file = temp.newFile("$label.m4a")
            val saved = repo.saveNewRecordingMetadata(file, "", type, 0, 10_000, 10.0,
                "MIC", true, direction)
            assertEquals(if (type == CallType.MANUAL) "Ghi âm trực tiếp" else "Cuộc gọi Zalo", saved.callerName)
            val result = repo.renameRecording(repo.toggleFavorite(saved), "Lan $label")
            assertEquals(direction.wireValue, JSONObject(repo.sidecarFile(result.file).readText()).getString("call_direction"))
            assertTrue(result.silentWarning)
            assertEquals(label, result.callLabel)
        }
        check(CallType.VOICE, CallDirection.INCOMING, "Gọi đến")
        check(CallType.VOICE, CallDirection.OUTGOING, "Gọi đi")
        check(CallType.VIDEO, CallDirection.INCOMING, "Video đến")
        check(CallType.GROUP_VIDEO, CallDirection.OUTGOING, "Video đi")
        check(CallType.MANUAL, CallDirection.MANUAL, "Ghi âm tay")
    }

    @Test fun lateCallerNameAlsoAppliesToPreservedAudioWithoutOverwritingExistingFile() {
        val repo = RecordingRepository(temp.root)
        val start = time("2026-12-15 01:23:14")
        val file = repo.uniqueAudioFile("Cuộc gọi Zalo", start).apply { writeText("new") }
        val existing = repo.uniqueAudioFile("Lan", start).apply { writeText("old") }
        val saved = repo.finalizeAudioName(file, "Lan", start)
        assertEquals("Lan - 01h23m14s - 15-12-2026_2.m4a", saved.name)
        assertEquals("new", saved.readText())
        assertEquals("old", existing.readText())
    }

    @Test fun legacyDisplayDoesNotRewriteOldFiles() {
        val repo = RecordingRepository(temp.root)
        val file = temp.newFile("legacy.m4a")
        val meta = repo.sidecarFile(file)
        val old = """{"caller_name":"Lan (Phần 1)","call_type":"voice"}"""
        meta.writeText(old)
        assertEquals("Lan", repo.findByFile(file)!!.callerName)
        assertEquals("Cuộc gọi thoại", repo.findByFile(file)!!.callLabel)
        assertEquals(old, meta.readText())
        meta.writeText("""{"caller_name":"Lan (Phần 2)","call_type":"video","call_direction":"unknown"}""")
        assertEquals("Lan (ghi tiếp)", repo.findByFile(file)!!.callerName)
        assertEquals("Gọi video", repo.findByFile(file)!!.callLabel)
    }

    @Test fun directionSurvivesGenericHeaderAndResetsForNextCall() {
        val tracker = CallTracker()
        fun sample(now: Long, vararg text: String) {
            val ui = CallTitleParser.analyzeZaloScreen("com.zing.zalo", "InCallActivity", text.toList(), true)
            tracker.update(now, ui, true, false, true, true, true, false)
        }
        sample(0, "Cuộc gọi đến", "Trả lời")
        sample(500, "Kết thúc", "00:01")
        assertEquals(CallDirection.INCOMING, tracker.direction)
        sample(900, "Tin nhắn")
        sample(1200, "Đang gọi")
        sample(2000, "Kết thúc", "00:01")
        assertEquals(CallDirection.OUTGOING, tracker.direction)
        tracker.reset()
        sample(3000, "Cuộc gọi đến", "00:05")
        assertEquals(CallDirection.INCOMING, tracker.direction)
    }
}
