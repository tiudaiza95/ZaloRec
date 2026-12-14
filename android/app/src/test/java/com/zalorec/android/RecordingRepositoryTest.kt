package com.zalorec.android

import com.zalorec.android.data.RecordingRepository
import com.zalorec.android.model.CallType
import com.zalorec.android.model.LibraryFilter
import com.zalorec.android.model.TimestampMark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RecordingRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun saveLoadSearchFilterRenameAndDeleteLifecycle() {
        val repo = RecordingRepository(tempFolder.newFolder("recs"))

        val f1 = repo.uniqueAudioFile("Con Gái", 1_700_000_100_000L, "m4a")
        f1.writeBytes(ByteArray(2048))
        val item1 = repo.saveNewRecordingMetadata(
            audioFile = f1,
            callerName = "Con Gái",
            callType = CallType.VIDEO,
            startedAtMs = 1_700_000_100_000L,
            endedAtMs = 1_700_000_165_000L,
            durationSec = 65.0,
            timestamps = listOf(TimestampMark(12.0, "Hẹn khám bệnh")),
            audioSourceUsed = "Nhận diện giọng nói",
            silentWarning = false
        )

        val f2 = repo.uniqueAudioFile("Chú Tư", 1_700_000_200_000L, "m4a")
        f2.writeBytes(ByteArray(1024))
        val item2 = repo.saveNewRecordingMetadata(
            audioFile = f2,
            callerName = "Chú Tư",
            callType = CallType.VOICE,
            startedAtMs = 1_700_000_200_000L,
            endedAtMs = 1_700_000_230_000L,
            durationSec = 30.0,
            timestamps = emptyList(),
            audioSourceUsed = "Micro chuẩn",
            silentWarning = false
        )

        repo.toggleFavorite(item1)
        repo.updateNote(item1, "Nhớ uống thuốc buổi sáng")
        repo.saveAiResult(item1, "Tóm tắt thử nghiệm", "Chép lời thử nghiệm")

        val listed = repo.listRecordings()
        assertEquals(2, listed.size)

        // Accent-insensitive Vietnamese search across note & caller name
        val searched = repo.filterAndSearch(listed, "uong thuoc con gai", LibraryFilter.ALL)
        assertEquals(1, searched.size)
        assertEquals("Con Gái", searched[0].callerName)

        // Video and Favorite filters
        assertEquals(1, repo.filterAndSearch(listed, "", LibraryFilter.VIDEO).size)
        assertEquals(1, repo.filterAndSearch(listed, "", LibraryFilter.VOICE).size)
        assertEquals(1, repo.filterAndSearch(listed, "", LibraryFilter.FAVORITE).size)

        // Minutes export formatting
        val minutes = repo.formatCallMinutes(searched[0])
        assertTrue(minutes.contains("Nhớ uống thuốc buổi sáng"))
        assertTrue(minutes.contains("Hẹn khám bệnh"))
        assertTrue(minutes.contains("Tóm tắt thử nghiệm"))

        // Rename preserves metadata and renames audio + sidecar files cleanly
        val renamed = repo.renameRecording(item2, "Bác Tư Hàng Xóm")
        assertTrue(renamed.file.exists())
        assertTrue(File(renamed.file.parentFile, "${renamed.file.name}.json").exists())
        assertFalse(f2.exists())
        assertEquals("Bác Tư Hàng Xóm", renamed.callerName)

        // Retention cleanup deletes expired non-favorites, keeps favorites
        f1.setLastModified(1_000_000L)
        renamed.file.setLastModified(1_000_000L)
        val removed = repo.cleanupExpired(retentionDays = 30, nowMs = 1_700_000_500_000L)
        assertEquals(1, removed)
        assertTrue(f1.exists())
        assertFalse(renamed.file.exists())
    }

    @Test
    fun concurrentInstancesShareDirectoryLockAndSafeRenameMissingFile() {
        val dir = tempFolder.newFolder("shared_recs")
        val repoA = RecordingRepository(dir)
        val repoB = RecordingRepository(dir)

        val favFile = repoA.uniqueAudioFile("Mẹ Yêu", 1_700_000_300_000L, "m4a")
        favFile.writeBytes(ByteArray(2048))
        val favItem = repoA.saveNewRecordingMetadata(
            audioFile = favFile,
            callerName = "Mẹ Yêu",
            callType = CallType.VOICE,
            startedAtMs = 1_700_000_300_000L,
            endedAtMs = 1_700_000_320_000L,
            durationSec = 20.0,
            timestamps = emptyList(),
            audioSourceUsed = "VOICE_RECOGNITION",
            silentWarning = false
        )
        repoB.toggleFavorite(favItem)
        favItem.file.setLastModified(1_000L)
        assertEquals(0, repoA.cleanupExpired(retentionDays = 1, nowMs = 1_700_000_500_000L))
        assertTrue(favItem.file.exists())

        val renamed = repoB.renameRecording(favItem, "Mẹ Yêu Mới")
        assertTrue(renamed.favorite)
        assertTrue(renamed.file.exists())
        assertFalse(favFile.exists())
        assertFalse(File(dir, "${favFile.name}.json").exists())

        // Missing source file rename must not leave an orphan sidecar JSON
        val ghostAudio = File(dir, "ghost_missing.m4a")
        val ghostItem = repoA.findByFile(renamed.file)!!.copy(file = ghostAudio, fileName = ghostAudio.name)
        repoA.renameRecording(ghostItem, "Bị Thiếu")
        assertFalse(File(dir, "Bị Thiếu.m4a.json").exists())
    }
}
