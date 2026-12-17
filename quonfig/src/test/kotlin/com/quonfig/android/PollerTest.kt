package com.quonfig.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Port of sdk-swift `PollerTests.swift`, plus the coroutine scheduler and a lifecycle-style restart while auth-failed. */
@OptIn(ExperimentalCoroutinesApi::class)
class PollerTest {
    /** Counts fetches; [block] holds the next fetch open until [release]. */
    private class Recorder {
        val count = AtomicInteger()

        @Volatile private var gate: CompletableDeferred<Unit>? = null

        fun block() {
            gate = CompletableDeferred()
        }

        fun release() {
            gate?.complete(Unit)
        }

        suspend fun record() {
            count.incrementAndGet()
            val g = gate
            if (g != null) {
                g.await()
                gate = null
            }
        }
    }

    @Test
    fun zeroOrNegativeIntervalDisablesPolling() {
        val scheduler = ManualPollScheduler()
        val poller = Poller({}, scheduler)
        poller.start(Duration.ZERO)
        assertFalse(poller.isRunning)
        assertNull(poller.currentInterval)
        poller.start((-5).seconds)
        assertFalse(poller.isRunning)
        assertTrue("nothing was scheduled", scheduler.live.isEmpty())
    }

    @Test
    fun startIsIdempotentSingleTimer() {
        val scheduler = ManualPollScheduler()
        val poller = Poller({}, scheduler)
        poller.start(10.seconds)
        val gen1 = poller.currentGeneration
        poller.start(10.seconds)
        assertTrue("restart bumps the generation", poller.currentGeneration > gen1)
        assertEquals(1, scheduler.live.size)
        assertTrue(poller.isRunning)
        poller.stop()
        assertFalse(poller.isRunning)
        assertNull(poller.currentInterval)
        assertTrue(scheduler.live.isEmpty())
    }

    @Test
    fun refreshNowFiresOneFetch() =
        runTest {
            val rec = Recorder()
            val poller = Poller({ rec.record() }, ManualPollScheduler())
            poller.refreshNow()
            assertEquals(1, rec.count.get())
        }

    @Test
    fun aFailedFetchIsSwallowedAndTheTimerKeepsRunning() =
        runTest {
            val scheduler = ManualPollScheduler()
            val calls = AtomicInteger()
            val poller =
                Poller({
                    calls.incrementAndGet()
                    error("boom")
                }, scheduler, CapturingLogSink())
            poller.start(30.seconds)
            scheduler.fire()
            scheduler.fire()
            assertEquals(2, calls.get())
            assertEquals(30.seconds to true, scheduler.liveWait)
        }

    @Test
    fun concurrentRefreshCoalescesIntoOneFollowUp() =
        runTest {
            val rec = Recorder()
            val poller = Poller({ rec.record() }, ManualPollScheduler())
            rec.block()
            val first = async { poller.refreshNow() }
            runCurrent()
            assertTrue("first fetch in flight", poller.isFetching)
            poller.refreshNow()
            poller.refreshNow()
            poller.refreshNow()
            assertTrue("overlapping refreshes arm one follow-up", poller.hasPendingFollowUp)
            rec.release()
            first.await()
            assertEquals("3 overlapping refreshes fold into 1 follow-up", 2, rec.count.get())
            assertFalse(poller.hasPendingFollowUp)
            assertFalse(poller.isFetching)
        }

    @Test
    fun stopDuringFetchDiscardsFollowUp() =
        runTest {
            val rec = Recorder()
            val poller = Poller({ rec.record() }, ManualPollScheduler())
            rec.block()
            val first = async { poller.refreshNow() }
            runCurrent()
            poller.refreshNow()
            assertTrue(poller.hasPendingFollowUp)
            poller.stop()
            rec.release()
            first.await()
            assertEquals(1, rec.count.get())
        }

    @Test
    fun updateContextDuringInFlightFetchStillRefetches() =
        runTest {
            val rec = Recorder()
            val scheduler = ManualPollScheduler()
            val poller = Poller({ rec.record() }, scheduler)
            poller.start(100.seconds)
            rec.block()
            val first = async { poller.refreshNow() }
            runCurrent()
            assertTrue(poller.isFetching)
            poller.updateContext()
            rec.release()
            first.await()
            assertEquals("the new context's fetch runs after the in-flight one lands", 2, rec.count.get())
            assertTrue("updateContext resumes the timer", poller.isRunning)
            assertEquals(1, scheduler.live.size)
        }

    @Test
    fun updateContextCancelsAHungFetchSoTheNewContextDoesNotWaitForIt() =
        runTest {
            val calls = AtomicInteger()
            val poller =
                Poller({
                    if (calls.incrementAndGet() == 1) awaitCancellation()
                }, ManualPollScheduler())
            val hung = async { poller.refreshNow() }
            runCurrent()
            assertTrue(poller.isFetching)
            val switched = async { poller.updateContext() }
            runCurrent()
            assertTrue("the hung fetch was abandoned", hung.isCompleted)
            assertTrue(switched.isCompleted)
            assertEquals("the new context's fetch ran", 2, calls.get())
            assertFalse(poller.isFetching)
        }

    @Test
    fun updateContextBumpsGenerationRefetchesAndResumesTheTimer() =
        runTest {
            val rec = Recorder()
            val poller = Poller({ rec.record() }, ManualPollScheduler())
            poller.start(100.seconds)
            val before = poller.currentGeneration
            poller.updateContext()
            assertTrue(poller.currentGeneration > before)
            assertEquals(1, rec.count.get())
            assertEquals(100.seconds, poller.currentInterval)
        }

    @Test
    fun aStaleTickIsIgnored() =
        runTest {
            val rec = Recorder()
            val scheduler = ManualPollScheduler()
            val poller = Poller({ rec.record() }, scheduler)
            poller.start(10.seconds)
            val stale = scheduler.live.single()
            poller.start(10.seconds)
            stale.handler()
            assertEquals("a tick from before the restart does nothing", 0, rec.count.get())
        }

    @Test
    fun coroutineSchedulerTicksOneIntervalAfterStartThenRepeats() =
        runTest {
            val rec = Recorder()
            val poller = Poller({ rec.record() }, CoroutinePollScheduler(backgroundScope))
            poller.start(60.seconds)
            advanceTimeBy(59_999.milliseconds)
            assertEquals("no immediate fetch", 0, rec.count.get())
            advanceTimeBy(2.milliseconds)
            assertEquals(1, rec.count.get())
            advanceTimeBy(120.seconds)
            assertEquals(3, rec.count.get())
            poller.stop()
            advanceTimeBy(600.seconds)
            assertEquals(3, rec.count.get())
        }

    @Test
    fun coroutineSchedulerKeepsCadenceWhileAFetchIsSlow() =
        runTest {
            val rec = Recorder()
            val poller = Poller({ rec.record() }, CoroutinePollScheduler(backgroundScope))
            rec.block()
            poller.start(10.seconds)
            advanceTimeBy(35.seconds)
            assertEquals("ticks during a hung fetch fold into the follow-up", 1, rec.count.get())
            assertTrue(poller.hasPendingFollowUp)
            rec.release()
            runCurrent()
            assertEquals(2, rec.count.get())
            poller.stop()
        }

    /** Background (stop) then foreground (start) while auth-failed re-arms the probe, not the cadence. */
    @Test
    fun restartWhileAuthFailedKeepsTheProbe() =
        runTest {
            val scheduler = ManualPollScheduler()
            val logs = CapturingLogSink()
            val rejected =
                AuthRejectedException(401, "primary.test:443", listOf(LegStatus(0, 401)), true, LoaderException.AllUrlsFailed("x"))
            val poller = Poller({ throw rejected }, scheduler, logs) { 222.seconds }
            poller.start(60.seconds)
            scheduler.fire()
            assertTrue(poller.isAuthFailed)
            poller.stop()
            assertTrue(scheduler.live.isEmpty())
            poller.start(60.seconds)
            assertEquals(222.seconds to false, scheduler.liveWait)
            assertEquals(1, logs.count(QuonfigLogLevel.ERROR, AuthFailureTest.ERROR_PATTERN))
        }
}
