package com.quonfig.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The telemetry transport contract
 * (`integration-test-data/chaos/telemetry-transport-contract.md`), mobile
 * defaults: T1-T8 against the real on-disk queue, a scripted endpoint, virtual
 * time and a capturing logger. Ticks fire from the reporter's own loop as the
 * clock advances, except in T7, which calls the tick directly.
 */
class TelemetryTransportTest {
    @get:Rule val tmp = TemporaryFolder()

    private val fail503 = TelemetryStub.Step.Status(503)
    private val ok = TelemetryStub.Step.Status(200)

    // T1 - Timeout aborts and retains (P1, P5, P7)

    @Test
    fun t1TimeoutAbortsAndRetains() =
        runTest {
            val f = telemetryFixture(tmp.newFolder())
            f.stub.script(TelemetryStub.Step.Hang, ok)
            f.record("A")
            advance(60_000)
            assertEquals(1, f.stub.postCount)
            advance(15_000)
            assertEquals(1, f.stub.postCount)
            assertEquals(1, f.retainedCount)
            assertEquals(0, f.logCount(QuonfigLogLevel.WARN))
            assertEquals(0, f.logCount(QuonfigLogLevel.ERROR))
            assertTrue(f.logCount(QuonfigLogLevel.DEBUG) >= 1)

            advance(45_000)
            assertEquals(2, f.stub.postCount)
            assertEquals(f.stub.sha(0), f.stub.sha(1))
            assertEquals(0, f.retainedCount)
            assertEquals(1, f.logs.lines.count { it.first == QuonfigLogLevel.INFO && it.second.contains("recover", ignoreCase = true) })
            assertEquals(0, f.logCount(QuonfigLogLevel.WARN))
        }

    @Test
    fun t1DefaultTimeoutsAre15sOverallAnd5sConnect() {
        assertEquals(15.seconds, TelemetryPolicy().timeout)
        val reporter = TelemetryReporter.create(QuonfigOptions.Builder("qf_pk_x").build(), tmp.newFolder(), CapturingLogSink())!!
        val http = reporter.httpClientForTesting as UrlConnectionHttpClient
        assertEquals(5.seconds, http.connectTimeout)
        assertEquals(15.seconds, http.callTimeout)
        assertEquals(15.seconds, http.readTimeout)
    }

    // T2 - 5xx retains verbatim and resends (P4, P5)

    @Test
    fun t2FiveHundredRetainsVerbatimAndResends() =
        runTest {
            val f = telemetryFixture(tmp.newFolder())
            f.stub.script(fail503, fail503, ok, ok)
            f.record("A")
            advance(60_000)
            assertEquals(1, f.retainedCount)
            f.record("B")
            advance(60_000)
            assertEquals(2, f.stub.postCount)
            assertEquals(2, f.retainedCount)
            advance(60_000)
            assertEquals(4, f.stub.postCount)
            assertEquals(f.stub.sha(0), f.stub.sha(1))
            assertEquals(f.stub.sha(1), f.stub.sha(2))
            assertTrue(f.stub.body(3).contains("\"B-0\""))
            assertFalse(f.stub.body(3).contains("\"A-0\""))
            assertEquals(0, f.retainedCount)
            assertEquals(0, f.filesOnDisk())
        }

    // T3 - Non-retryable 4xx (P3)

    @Test
    fun t3aAuthFailureDisablesTelemetry() {
        for (status in listOf(401, 403, 404)) {
            runTest {
                val f = telemetryFixture(tmp.newFolder())
                f.stub.script(fail503, TelemetryStub.Step.Status(status))
                f.record("A")
                advance(60_000)
                assertEquals(1, f.retainedCount)
                f.record("B")
                advance(60_000)
                assertEquals("status $status", 1, f.logCount(QuonfigLogLevel.ERROR, "$status"))
                assertFalse(f.reporter.isEnabled)
                assertEquals(0, f.retainedCount)
                assertEquals(0, f.filesOnDisk())
                assertEquals(0, f.logCount(QuonfigLogLevel.WARN))
                val posts = f.stub.postCount
                repeat(3) {
                    f.record("C")
                    advance(60_000)
                }
                assertEquals(posts, f.stub.postCount)
                assertEquals(1, f.logCount(QuonfigLogLevel.ERROR))
            }
        }
    }

    @Test
    fun t3bPayloadRejectionDropsOneBatch() {
        for (status in listOf(400, 413, 422)) {
            runTest {
                val f = telemetryFixture(tmp.newFolder())
                f.stub.script(TelemetryStub.Step.Status(status), ok)
                f.record("A")
                advance(60_000)
                assertEquals(0, f.retainedCount)
                assertEquals("status $status", 1, f.logCount(QuonfigLogLevel.ERROR))
                assertEquals(0, f.logCount(QuonfigLogLevel.WARN))
                assertTrue(f.reporter.isEnabled)
                f.record("B")
                advance(60_000)
                assertEquals(2, f.stub.postCount)
                assertNotEquals(f.stub.body(0), f.stub.body(1))
            }
        }
    }

    @Test
    fun t3RequestTimeoutAndTooManyRequestsAreRetryable() {
        for (status in listOf(408, 429)) {
            runTest {
                val f = telemetryFixture(tmp.newFolder())
                f.stub.script(TelemetryStub.Step.Status(status))
                f.record("A")
                advance(60_000)
                assertEquals("status $status", 1, f.retainedCount)
                assertTrue(f.reporter.isEnabled)
            }
        }
    }

    @Test
    fun networkErrorIsRetryable() =
        runTest {
            val f = telemetryFixture(tmp.newFolder())
            f.stub.script(TelemetryStub.Step.Fail(IOException("connection reset")), ok)
            f.record("A")
            advance(60_000)
            assertEquals(1, f.retainedCount)
            assertEquals(0, f.logCount(QuonfigLogLevel.WARN))
            advance(60_000)
            assertEquals(2, f.stub.postCount)
            assertEquals(f.stub.sha(0), f.stub.sha(1))
        }

    // T4 - Retry-After and the 30s floor (P4)

    @Test
    fun t4aThirtySecondFloor() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), TelemetryPolicy(flushInterval = 8.seconds))
            f.stub.script(fail503, ok)
            f.record("A")
            advance(8_000)
            assertEquals(1, f.stub.postCount)
            repeat(3) {
                advance(8_000)
                assertEquals(1, f.stub.postCount)
            }
            advance(8_000)
            assertEquals(2, f.stub.postCount)
            assertEquals(f.stub.sha(0), f.stub.sha(1))
        }

    @Test
    fun t4bRetryAfterHonored() =
        runTest {
            val f = telemetryFixture(tmp.newFolder())
            f.stub.script(TelemetryStub.Step.Status(429, retryAfter = "120"), ok)
            f.record("A")
            advance(60_000)
            advance(60_000)
            assertEquals(1, f.stub.postCount)
            advance(60_000)
            assertEquals(2, f.stub.postCount)
            assertEquals(f.stub.sha(0), f.stub.sha(1))
        }

    @Test
    fun t4cRetryAfterClampedTo600s() =
        runTest {
            val f = telemetryFixture(tmp.newFolder())
            f.stub.script(TelemetryStub.Step.Status(503, retryAfter = "3600"), ok)
            f.record("A")
            advance(60_000)
            f.record("B")
            repeat(9) {
                advance(60_000)
                assertEquals(1, f.stub.postCount)
            }
            advance(60_000)
            assertEquals(2, f.stub.postCount)
            assertTrue(f.stub.body(1).contains("\"B-0\""))
            assertFalse(f.stub.body(1).contains("\"A-0\""))
            assertEquals(1, f.logCount(QuonfigLogLevel.WARN))
        }

    @Test
    fun retryAfterParsing() {
        val now = 1_000_000L
        assertEquals(120_000L, TelemetryReporter.parseRetryAfterMillis("120", now))
        assertEquals(600_000L, TelemetryReporter.parseRetryAfterMillis("3600", now))
        assertEquals(null, TelemetryReporter.parseRetryAfterMillis("soon", now))
        assertEquals(null, TelemetryReporter.parseRetryAfterMillis(null, now))
        // HTTP-date form, relative to now, with the same clamp.
        assertEquals(90_000L, TelemetryReporter.parseRetryAfterMillis("Thu, 01 Jan 1970 00:18:10 GMT", now))
        assertEquals(600_000L, TelemetryReporter.parseRetryAfterMillis("Fri, 02 Jan 1970 00:00:00 GMT", now))
        assertEquals(0L, TelemetryReporter.parseRetryAfterMillis("Thu, 01 Jan 1970 00:00:01 GMT", now))
    }

    @Test
    fun shortRetryAfterDoesNotShortenTheFloor() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), TelemetryPolicy(flushInterval = 8.seconds))
            f.stub.script(TelemetryStub.Step.Status(503, retryAfter = "5"), ok)
            f.record("A")
            advance(8_000)
            repeat(3) { advance(8_000) }
            assertEquals(1, f.stub.postCount)
            advance(8_000)
            assertEquals(2, f.stub.postCount)
        }

    // T5 - Caps under outage (P5, P6)

    @Test
    fun t5QueueCaps() =
        runTest {
            val f = telemetryFixture(tmp.newFolder())
            f.stub.always(fail503)
            val firstBodyOf = HashMap<String, String>()
            for (k in 1..8) {
                f.record("E$k")
                advance(60_000)
                assertTrue(f.retainedCount <= 5)
                assertTrue(f.retainedBytes <= 524_288)
                val last = f.stub.postCount - 1
                for (j in 1..8) {
                    if (f.stub.body(last).contains("\"E$j-0\"")) firstBodyOf.putIfAbsent("E$j", f.stub.sha(last))
                }
            }
            assertEquals(5, f.retainedCount)
            assertEquals(5, f.filesOnDisk())
            f.stub.always(ok)
            val before = f.stub.postCount
            advance(60_000)
            assertEquals(before + 5, f.stub.postCount)
            for ((i, set) in listOf("E4", "E5", "E6", "E7", "E8").withIndex()) {
                val body = f.stub.body(before + i)
                assertTrue("post $i carries $set", body.contains("\"$set-0\""))
                firstBodyOf[set]?.let { assertEquals(it, f.stub.sha(before + i)) }
            }
            assertFalse((before until f.stub.postCount).any { f.stub.body(it).contains("\"E1-0\"") })
            assertEquals(0, f.retainedCount)
        }

    @Test
    fun t5MaxAge() =
        runTest {
            val f = telemetryFixture(tmp.newFolder())
            f.stub.always(fail503)
            for (set in listOf("S1", "S2", "S3")) {
                f.record(set)
                advance(60_000)
            }
            assertEquals(3, f.retainedCount)
            repeat(6) { advance(60_000) }
            assertEquals(0, f.retainedCount)
            assertEquals(0, f.filesOnDisk())
            f.stub.always(ok)
            val before = f.stub.postCount
            advance(60_000)
            for (i in before until f.stub.postCount) {
                assertFalse(listOf("S1", "S2", "S3").any { f.stub.body(i).contains("\"$it-0\"") })
            }
        }

    @Test
    fun t5OversizeBatchIsDroppedNotRetained() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), TelemetryPolicy(maxRetainedBytes = 4096))
            f.stub.always(fail503)
            f.record("K", n = 40)
            advance(60_000)
            assertEquals(1, f.stub.postCount)
            assertTrue(f.stub.body(0).length > 4096)
            assertEquals(0, f.retainedCount)
            assertEquals(0, f.retainedBytes)
            assertEquals(0, f.filesOnDisk())
            assertEquals(1, f.logCount(QuonfigLogLevel.WARN))
        }

    @Test
    fun t5ShippedDefaults() {
        val p = TelemetryPolicy()
        assertEquals(60.seconds, p.flushInterval)
        assertEquals(15.seconds, p.timeout)
        assertEquals(5, p.maxRetainedBatches)
        assertEquals(524_288, p.maxRetainedBytes)
        assertEquals(5.minutes, p.maxRetainedAge)
        assertEquals(10_000, p.maxEvaluationSummaries)
    }

    @Test
    fun t5AggregatorCap() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), TelemetryPolicy(maxEvaluationSummaries = 3))
            f.record("K", n = 5)
            f.store.isEnabled("K-0")
            advance(60_000)
            val body = org.json.JSONObject(f.stub.body(0))
            val summaries =
                body
                    .getJSONArray("events")
                    .getJSONObject(0)
                    .getJSONObject("summaries")
                    .getJSONArray("summaries")
            assertEquals(3, summaries.length())
            val k0 = (0 until summaries.length()).map { summaries.getJSONObject(it) }.single { it.getString("key") == "K-0" }
            assertEquals(2, k0.getJSONArray("counters").getJSONObject(0).getInt("count"))
            assertFalse(f.stub.body(0).contains("\"K-3\""))
        }

    // T6 - Logging episodes (P7)

    @Test
    fun t6aBlipLogsNoWarn() =
        runTest {
            val f = telemetryFixture(tmp.newFolder())
            f.stub.script(fail503, ok)
            f.record("A")
            advance(60_000)
            advance(60_000)
            assertEquals(0, f.logCount(QuonfigLogLevel.WARN))
            assertEquals(1, f.logCount(QuonfigLogLevel.INFO, "recovered"))
            assertTrue(f.logCount(QuonfigLogLevel.DEBUG) >= 1)
        }

    @Test
    fun t6bcSustainedFailureWarnsOnceThenSummarizesEveryTenMinutes() =
        runTest {
            val f = telemetryFixture(tmp.newFolder())
            f.stub.always(fail503)
            val sets = (1..30).map { "W$it" }
            val store = storeWith(flagSetEvaluations(sets, perSet = 1))
            store.exposureRecorder = f.reporter::record

            fun tick(i: Int) {
                store.isEnabled("W$i-0")
                advance(60_000)
            }
            for (i in 1..5) tick(i)
            assertEquals(0, f.logCount(QuonfigLogLevel.WARN))
            tick(6)
            assertEquals(1, f.logCount(QuonfigLogLevel.WARN))
            val warn =
                f.logs.lines
                    .single { it.first == QuonfigLogLevel.WARN }
                    .second
            assertTrue(warn, warn.contains("503") && warn.contains("5/5") && warn.contains("1 batch(es) dropped"))
            for (i in 7..15) tick(i)
            assertEquals(1, f.logCount(QuonfigLogLevel.WARN))
            tick(16)
            assertEquals(2, f.logCount(QuonfigLogLevel.WARN))
            assertTrue(
                f.logs.lines
                    .last { it.first == QuonfigLogLevel.WARN }
                    .second
                    .contains("10 batch(es) dropped"),
            )
            for (i in 17..20) tick(i)
            assertEquals(2, f.logCount(QuonfigLogLevel.WARN))
            f.stub.always(ok)
            advance(60_000)
            assertEquals(1, f.logCount(QuonfigLogLevel.INFO, "recovered"))
            assertEquals(0, f.logCount(QuonfigLogLevel.ERROR))
        }

    // T7 - One POST in flight (P2)

    @Test
    fun t7OnePostInFlight() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            val release = CompletableDeferred<Int>()
            f.stub.script(TelemetryStub.Step.Gate(release), ok)
            f.record("A")
            val first = launch { f.reporter.tick() }
            testScheduler.runCurrent()
            assertEquals(1, f.stub.postCount)
            assertTrue(f.reporter.isPostInFlight)
            f.record("B")
            f.reporter.tick()
            f.record("C")
            f.reporter.tick()
            assertEquals(1, f.stub.postCount)
            release.complete(200)
            first.join()
            f.reporter.tick()
            assertEquals(2, f.stub.postCount)
            val body = f.stub.body(1)
            assertTrue(body.contains("\"B-0\"") && body.contains("\"C-0\""))
            assertFalse(body.contains("\"A-0\""))
        }

    // Disk queue survives a restart

    @Test
    fun retainedBatchesFromAnEarlierProcessAreSentVerbatimOnTheNextStart() =
        runTest {
            val dir = tmp.newFolder()
            val first = telemetryFixture(dir, instanceHash = "first-process")
            first.stub.always(fail503)
            first.record("A")
            advance(60_000)
            assertEquals(1, first.filesOnDisk())
            val sent = first.stub.sha(0)
            first.reporter.stop()

            val second = telemetryFixture(dir, instanceHash = "second-process")
            advance(60_000)
            assertEquals(1, second.stub.postCount)
            assertEquals(sent, second.stub.sha(0))
            assertTrue(second.stub.body(0).contains("first-process"))
            assertEquals(0, second.filesOnDisk())
        }

    @Test
    fun restoreReappliesTheCapsOldestFirst() =
        runTest {
            val dir = tmp.newFolder()
            val first = telemetryFixture(dir)
            first.stub.always(fail503)
            for (k in 1..5) {
                first.record("E$k")
                advance(60_000)
            }
            assertEquals(5, first.filesOnDisk())
            first.reporter.stop()
            val second = telemetryFixture(dir, TelemetryPolicy(maxRetainedBatches = 2))
            advance(60_000)
            assertEquals(2, second.stub.postCount)
            assertTrue(second.stub.body(0).contains("\"E4-0\""))
            assertTrue(second.stub.body(1).contains("\"E5-0\""))
        }

    // Final flush (P8) edge cases

    @Test
    fun finalFlushDuringAPostInFlightWritesTheWindowToDiskAndDoesNotDrain() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            val release = CompletableDeferred<Int>()
            f.stub.script(TelemetryStub.Step.Gate(release))
            f.record("A")
            val first = launch { f.reporter.tick() }
            testScheduler.runCurrent()
            assertTrue(f.reporter.isPostInFlight)
            f.record("B")
            f.reporter.finalFlush()
            // The live window is on disk even though a POST was in flight.
            assertEquals(2, f.filesOnDisk())
            release.complete(200)
            first.join()
            // The in-flight drain stops at shutdown: B is not POSTed, it stays on disk.
            assertEquals(1, f.stub.postCount)
            assertEquals(1, f.filesOnDisk())
            val left =
                f.dir
                    .walkTopDown()
                    .first { it.isFile && it.name.endsWith(".json") }
                    .readText()
            assertTrue(left.contains("\"B-0\""))
            f.record("C")
            f.reporter.tick()
            assertEquals(1, f.stub.postCount)
        }

    @Test
    fun finalFlushHonorsRetryAfter() =
        runTest {
            val f = telemetryFixture(tmp.newFolder())
            f.stub.script(TelemetryStub.Step.Status(429, retryAfter = "600"))
            f.record("A")
            advance(60_000)
            assertEquals(1, f.stub.postCount)
            advance(60_000)
            f.record("B")
            f.reporter.stop()
            f.reporter.finalFlush()
            assertEquals(1, f.stub.postCount)
            assertEquals(2, f.filesOnDisk())
        }

    @Test
    fun finalFlushHonorsTheThirtySecondFloor() =
        runTest {
            val f = telemetryFixture(tmp.newFolder())
            f.stub.script(fail503)
            f.record("A")
            advance(60_000)
            assertEquals(1, f.stub.postCount)
            advance(10_000)
            f.record("B")
            f.reporter.stop()
            f.reporter.finalFlush()
            assertEquals(1, f.stub.postCount)
            assertEquals(2, f.filesOnDisk())
        }

    @Test
    fun noCountsAreRecordedAfterShutdown() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            f.reporter.finalFlush()
            f.record("A")
            assertEquals(0, f.reporter.counterCount)
        }

    @Test
    fun staleLeftoverTempFilesAreCleanedOnLoad() {
        val dir = tmp.newFolder()
        // A crash between write and rename; old enough that no live writer still owns it.
        java.io.File(dir, "000000000000001-deadbeef-00000001.tmp").apply {
            writeText("{}")
            setLastModified(System.currentTimeMillis() - 120_000)
        }
        val store = FileTelemetryQueueStore(dir)
        assertTrue(store.load().isEmpty())
        assertEquals(0, dir.listFiles()!!.size)
    }
}
