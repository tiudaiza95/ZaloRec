package com.zalorec.android

import com.zalorec.android.model.CallType
import com.zalorec.android.service.*
import com.zalorec.android.util.CallSignals
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors

class DiagnosticLogTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun concurrentRotationAndClearAreDurable() {
        val dir = folder.newFolder()
        val file = File(dir, "diagnostic.log")
        DiagnosticLog.init(dir)
        DiagnosticLog.event(LogEvent.accessibilityOn)
        val pool = Executors.newFixedThreadPool(8)
        try {
            (1..8).map { n ->
                pool.submit {
                    repeat(200) { DiagnosticLog.saved(n.toDouble()) }
                }
            }.forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        DiagnosticLog.flush()
        assertEquals(100, file.readLines().size)
        assertTrue(file.length() in 1L until 32768)
        assertEquals(DiagnosticLog.read(), file.readText())
        assertTrue(file.readLines().all { Regex("""\d{2}:\d{2}:\d{2} saved\(sec=[1-8]\)""").matches(it) })
        DiagnosticLog.init(folder.newFolder())
        DiagnosticLog.init(dir)
        assertEquals(file.readText(), DiagnosticLog.read())
        DiagnosticLog.event(LogEvent.startOk)
        DiagnosticLog.clear()
        DiagnosticLog.flush()
        assertEquals("", DiagnosticLog.read())
        assertFalse(file.exists())
    }

    @Test fun repeatedFlagsCoalesceAndWorstCaseFileFits() {
        val dir = folder.newFolder()
        DiagnosticLog.init(dir)
        val flags = CallSignals(false, false, false, false, false, false)
        fun log(screen: Boolean) = DiagnosticLog.detection(Sample.watchdog, false, false,
            CallType.GROUP_VIDEO, flags, false, screen)
        repeat(10) { log(false) }
        assertEquals(1, DiagnosticLog.read().lines().size)
        repeat(130) { log(it % 2 == 0) }
        DiagnosticLog.flush()
        val file = File(dir, "diagnostic.log")
        assertEquals(100, file.readLines().size)
        assertTrue(file.length() in 1L until 32768)
        assertTrue(file.readText().contains("callType=GROUP_VIDEO"))
    }
}
