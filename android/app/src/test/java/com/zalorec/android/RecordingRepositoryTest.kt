package com.zalorec.android

import com.zalorec.android.data.RecordingRepository
import com.zalorec.android.model.CallType
import com.zalorec.android.model.LibraryFilter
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
    fun cleanupExpiredPreservesStarredAudioAndMetadata() {
        val repo = RecordingRepository(tempFolder.newFolder("retention"))
        val old = 1_700_000_000_000L
        val favorite = File(repo.recordingsDir, "starred.m4a").apply { writeText("keep") }
        val ordinary = File(repo.recordingsDir, "ordinary.m4a").apply { writeText("expire") }
        repo.toggleFavorite(requireNotNull(repo.findByFile(favorite)))
        repo.sidecarFile(ordinary).writeText("{}")
        val metadata = repo.sidecarFile(favorite).readText()
        assertTrue(favorite.setLastModified(old))
        assertTrue(ordinary.setLastModified(old))

        assertEquals(1, repo.cleanupExpired(retentionDays = 1, nowMs = old + 2 * 86_400_000L))
        assertEquals("keep", favorite.readText())
        assertEquals(metadata, repo.sidecarFile(favorite).readText())
        assertTrue(repo.findByFile(favorite)?.favorite == true)
        assertFalse(ordinary.exists())
        assertFalse(repo.sidecarFile(ordinary).exists())
    }

    @Test
    fun legacySidecarSurvivesStarAndRenameAndCorruptionDoesNotTriggerDeletion() {
        val repo = RecordingRepository(tempFolder.newFolder("legacy"))
        val file = File(repo.recordingsDir, "legacy.m4a").apply { writeText("audio") }
        val legacy = """{"caller_name":"Mẹ","summary":"S","note":"N","transcription":"T","timestamps":[{"time":4}]}"""
        repo.sidecarFile(file).writeText(legacy)
        val item = requireNotNull(repo.findByFile(file))
        assertEquals("Mẹ", item.callerName)
        val renamed = repo.renameRecording(repo.toggleFavorite(item), "Gia đình")
        val sidecar = repo.sidecarFile(renamed.file)
        val json = org.json.JSONObject(sidecar.readText())
        assertTrue(renamed.favorite)
        assertEquals("N", json.getString("note"))
        assertEquals("S", json.getString("summary"))
        assertEquals("T", json.getString("transcription"))
        assertEquals(4, json.getJSONArray("timestamps").getJSONObject(0).getInt("time"))
        sidecar.writeText("""{"favorite":true,""")
        assertTrue(renamed.file.setLastModified(1_000L))
        assertEquals(0, repo.cleanupExpired(1))
        assertEquals(1, repo.listRecordings().size)
    }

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
            audioSourceUsed = "Micro chuẩn",
            silentWarning = false
        )

        repo.toggleFavorite(item1)

        val listed = repo.listRecordings()
        assertEquals(2, listed.size)

        // Accent-insensitive Vietnamese search by caller name
        val searched = repo.filterAndSearch(listed, "con gai", LibraryFilter.ALL)
        assertEquals(1, searched.size)
        assertEquals("Con Gái", searched[0].callerName)

        // Video and Favorite filters
        assertEquals(1, repo.filterAndSearch(listed, "", LibraryFilter.VIDEO).size)
        assertEquals(1, repo.filterAndSearch(listed, "", LibraryFilter.VOICE).size)
        assertEquals(1, repo.filterAndSearch(listed, "", LibraryFilter.FAVORITE).size)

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
