package com.quonfig.android

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Multi-process safety of the telemetry disk queue (plan section 9,
 * "Multi-process apps") and the background flush the lifecycle runs on ON_STOP.
 */
class TelemetryProcessQueueTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun theProcessTagIsAShortStableHashOfTheProcessName() {
        val main = TelemetryReporter.processTag("com.example.app")
        assertEquals(8, main.length)
        assertEquals(main, TelemetryReporter.processTag("com.example.app"))
        assertNotEquals(main, TelemetryReporter.processTag("com.example.app:sync"))
        assertFalse(main.contains("example"))
    }

    @Test
    fun batchFilesAreNamedPerProcess() =
        runTest {
            val dir = tmp.newFolder()
            val f = telemetryFixture(dir, startLoop = false, processTag = "aaaa1111")
            f.stub.always(TelemetryStub.Step.Status(503))
            f.record("A")
            f.reporter.tick()
            val names = dir.listFiles()!!.map { it.name }
            assertEquals(1, names.size)
            assertTrue(names.single(), names.single().matches(Regex("\\d{15}-aaaa1111-\\d{8}\\.json")))
        }

    @Test
    fun twoProcessesWithTheSameClockAndSequenceNeverCollide() {
        val dir = tmp.newFolder()
        val store = FileTelemetryQueueStore(dir)
        assertTrue(store.save(FileTelemetryQueueStore.batchId(5, "aaaa1111", 1), "a".toByteArray()))
        assertTrue(store.save(FileTelemetryQueueStore.batchId(5, "bbbb2222", 1), "b".toByteArray()))
        assertEquals(listOf("a", "b"), store.load().map { String(it.body) }.sorted())
    }

    @Test
    fun aTakenNameIsNeverOverwritten() {
        val dir = tmp.newFolder()
        val store = FileTelemetryQueueStore(dir)
        val id = FileTelemetryQueueStore.batchId(5, "aaaa1111", 1)
        assertTrue(store.save(id, "first".toByteArray()))
        assertFalse(store.save(id, "second".toByteArray()))
        assertEquals("first", String(store.load().single().body))
    }

    @Test
    fun theReporterMovesToTheNextSequenceWhenItsNameIsTaken() =
        runTest {
            val dir = tmp.newFolder()
            // A batch an earlier run of this process left at the name the next window would take.
            val taken = File(dir, FileTelemetryQueueStore.batchId(0, "aaaa1111", 1) + ".json")
            taken.writeText("{\"earlier\":true}")
            val f = telemetryFixture(dir, startLoop = false, processTag = "aaaa1111")
            f.stub.always(TelemetryStub.Step.Status(503))
            f.record("A")
            f.reporter.tick()
            assertEquals("{\"earlier\":true}", taken.readText())
            assertEquals(2, f.filesOnDisk())
            assertEquals(2, f.reporter.retainedCount)
        }

    @Test
    fun aFreshTempFileOfAnotherProcessIsLeftAlone() {
        val dir = tmp.newFolder()
        val inFlight = File(dir, FileTelemetryQueueStore.batchId(1, "bbbb2222", 1) + ".tmp")
        inFlight.writeText("{}")
        assertTrue(FileTelemetryQueueStore(dir).load().isEmpty())
        assertTrue(inFlight.exists())
    }

    @Test
    fun theBackgroundFlushPostsTheWindowAndKeepsTelemetryRunning() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            f.record("A")
            f.reporter.flushOnBackground()
            assertEquals(1, f.stub.postCount)
            assertEquals(0, f.retainedCount)
            // Unlike the shutdown flush, the reporter keeps counting and sending.
            f.record("B")
            advance(TelemetryPolicy.RESEND_FLOOR_MS)
            f.reporter.tick()
            assertEquals(2, f.stub.postCount)
        }

    @Test
    fun aFailedBackgroundFlushLeavesTheWindowOnDisk() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            f.stub.always(TelemetryStub.Step.Status(503))
            f.record("A")
            f.reporter.flushOnBackground()
            assertEquals(1, f.stub.postCount)
            assertEquals(1, f.filesOnDisk())
        }
}
