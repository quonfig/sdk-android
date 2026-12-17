package com.quonfig.android

import com.quonfig.android.ScriptedHttpClient.Step
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Auth-failure rule R1-R5 (plan 2026-10-07-sdk-auth-failure-rule.md, plan
 * section 7 Polling). Port of sdk-swift `AuthFailureTests.swift`: a per-leg
 * fake server, a manual poll scheduler that records every requested wait, a
 * scripted probe period T and a capturing log sink.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthFailureTest {
    companion object {
        const val ERROR_PATTERN = "config fetch rejected: the SDK key is invalid or revoked"
        const val INFO_PATTERN = "config fetch accepted; leaving auth-failed"
    }

    /** Each leg answers its current status; 0 means a transport timeout. */
    private class PerLegServer(
        @Volatile var primary: Int,
        @Volatile var secondary: Int,
    ) {
        private val body = Fixtures.text("eval-with-context.response.json")
        val client =
            HandlerHttpClient { leg, _ ->
                val status = if (leg == "primary") primary else secondary
                when (status) {
                    0 -> Step.Fail(SocketTimeoutException("timed out"))
                    200 -> Step.Respond(200, body)
                    else -> Step.Respond(status)
                }
            }

        fun set(
            primary: Int,
            secondary: Int,
        ) {
            this.primary = primary
            this.secondary = secondary
        }
    }

    private class Rig(
        val client: Quonfig,
        val server: PerLegServer,
        val scheduler: ManualPollScheduler,
        val logs: CapturingLogSink,
    )

    private suspend fun TestScope.rig(
        primary: Int,
        secondary: Int,
        pollInterval: Duration = 60.seconds,
        probes: List<Duration> = listOf(200, 150, 299, 151, 300).map { it.seconds },
    ): Rig {
        val server = PerLegServer(primary, secondary)
        val scheduler = ManualPollScheduler()
        val logs = CapturingLogSink()
        val queue = ArrayDeque(probes)
        val urls = listOf("https://primary.test", "https://secondary.test")
        val ctx = QuonfigContext.Builder().put("user", "key", "u_1").build()
        val options =
            QuonfigOptions
                .Builder("qf_pk_secret_key")
                .apiUrls(urls)
                .pollInterval(pollInterval)
                .logSink(logs)
                .build()
        // CONTINUE with one init attempt (the backoff outlasts the timeout), so a
        // failing first fetch still returns a client whose poll loop the test drives.
        val client =
            Quonfig.make(
                options = options,
                context = ctx,
                loader = Loader(options.sdkKey, ctx, urls, client = server.client, userAgent = "test", logSink = logs),
                persistence = InMemoryPersistence(),
                onInitFailure = OnInitFailure.CONTINUE,
                initTimeout = 200.milliseconds,
                pollScheduler = scheduler,
                authProbeDelay = { queue.removeFirstOrNull() ?: 222.seconds },
                initRetryBackoff = { 60.seconds },
                now = { testScheduler.currentTime },
                coroutineContext = backgroundScope.coroutineContext,
                // The cache read stays on the test scheduler, so virtual time covers all of init.
                ioContext = EmptyCoroutineContext,
            )
        return Rig(client, server, scheduler, logs)
    }

    @Test
    fun authClassEntersAfterOnePollCycleProbesSlowlyAndExitsOnSecondary200() =
        runTest {
            for (status in listOf(401, 403, 404, 410)) {
                val rig = rig(status, status)

                // The init fetch was rejected on both legs, but init never enters.
                assertEquals("$status: init must not enter", 0, rig.logs.count(QuonfigLogLevel.ERROR, ERROR_PATTERN))
                assertEquals(60.seconds to true, rig.scheduler.liveWait)

                // One failed poll cycle enters: one ERROR with status and host, never the key.
                rig.scheduler.fire()
                assertEquals("$status: one ERROR on entry", 1, rig.logs.count(QuonfigLogLevel.ERROR, ERROR_PATTERN))
                val line =
                    rig.logs.lines
                        .first { it.second.contains("config fetch rejected") }
                        .second
                assertTrue(line, line.contains("status=$status"))
                assertTrue(line, line.contains("host=primary.test:443"))
                assertFalse(line, line.contains("qf_pk_secret_key"))
                assertEquals("$status: first probe waits T, one-shot", 200.seconds to false, rig.scheduler.liveWait)

                // Rejected probes: DEBUG only, T re-drawn each time, no doubling, no give-up.
                val hitsBefore = rig.server.client.hits.size
                for (expected in listOf(150, 299, 151, 300)) {
                    rig.scheduler.fire()
                    assertEquals("$status: probe wait = T", expected.seconds to false, rig.scheduler.liveWait)
                }
                assertEquals("$status: each probe tries every leg", 8, rig.server.client.hits.size - hitsBefore)
                assertEquals(1, rig.logs.count(QuonfigLogLevel.ERROR, ERROR_PATTERN))
                assertTrue(rig.logs.count(QuonfigLogLevel.DEBUG, "probe rejected") >= 4)

                // The first accepted fetch on any leg exits: a secondary-only 200 is enough.
                rig.server.set(503, 200)
                rig.scheduler.fire()
                assertEquals("$status: one INFO on exit", 1, rig.logs.count(QuonfigLogLevel.INFO, INFO_PATTERN))
                assertEquals("$status: normal cadence resumes", 60.seconds to true, rig.scheduler.liveWait)
                assertTrue("$status: accepted envelope installed", rig.client.isEnabled("new-checkout"))

                rig.client.shutdown()
            }
        }

    @Test
    fun probeWaitIsMaxOfTAndPollInterval() =
        runTest {
            val rig = rig(401, 401, pollInterval = 600.seconds, probes = listOf(200.seconds, 299.seconds))
            assertEquals(600.seconds to true, rig.scheduler.liveWait)
            rig.scheduler.fire()
            assertEquals(1, rig.logs.count(QuonfigLogLevel.ERROR, ERROR_PATTERN))
            assertEquals("max(T=200, 600)", 600.seconds to false, rig.scheduler.liveWait)
            rig.scheduler.fire()
            assertEquals("max(T=299, 600)", 600.seconds to false, rig.scheduler.liveWait)
            rig.client.shutdown()
        }

    @Test
    fun primaryAuthPlusSecondary503Enters() =
        runTest {
            val rig = rig(401, 503)
            rig.scheduler.fire()
            assertEquals(1, rig.logs.count(QuonfigLogLevel.ERROR, ERROR_PATTERN))
            assertEquals(false, rig.scheduler.liveWait?.second)
            rig.client.shutdown()
        }

    @Test
    fun primaryAuthPlusSecondaryTimeoutEnters() =
        runTest {
            val rig = rig(403, 0)
            rig.scheduler.fire()
            assertEquals(1, rig.logs.count(QuonfigLogLevel.ERROR, ERROR_PATTERN))
            rig.client.shutdown()
        }

    @Test
    fun primary503PlusSecondaryAuthDoesNotEnter() =
        runTest {
            val rig = rig(503, 401)
            repeat(3) { rig.scheduler.fire() }
            assertEquals(0, rig.logs.count(QuonfigLogLevel.ERROR, ERROR_PATTERN))
            assertEquals(60.seconds to true, rig.scheduler.liveWait)
            rig.client.shutdown()
        }

    @Test
    fun primaryAuthPlusSecondary200DoesNotEnter() =
        runTest {
            val rig = rig(401, 200)
            rig.scheduler.fire()
            assertEquals(0, rig.logs.count(QuonfigLogLevel.ERROR, ERROR_PATTERN))
            assertEquals(60.seconds to true, rig.scheduler.liveWait)
            rig.client.shutdown()
        }

    @Test
    fun noLatchReentersAfterExit() =
        runTest {
            val rig = rig(401, 401)
            rig.scheduler.fire() // enter
            rig.server.set(200, 200)
            rig.scheduler.fire() // probe accepted: exit
            assertEquals(1, rig.logs.count(QuonfigLogLevel.INFO, INFO_PATTERN))
            rig.server.set(410, 410)
            rig.scheduler.fire() // poll rejected: enter again
            assertEquals(2, rig.logs.count(QuonfigLogLevel.ERROR, ERROR_PATTERN))
            assertEquals(false, rig.scheduler.liveWait?.second)
            rig.client.shutdown()
        }

    /** A foreground catch-up (refreshNow) is not a poll cycle: it never enters (R2). */
    @Test
    fun refreshNowNeverEnters() =
        runTest {
            val rig = rig(401, 401)
            repeat(3) { rig.client.refreshForTesting() }
            assertEquals(0, rig.logs.count(QuonfigLogLevel.ERROR, ERROR_PATTERN))
            assertEquals(60.seconds to true, rig.scheduler.liveWait)
            rig.client.shutdown()
        }

    @Test
    fun defaultProbeDelayIsUniformIn150To300AndRedrawn() {
        val draws = (0 until 200).map { Poller.randomAuthProbeDelay() }
        assertTrue(draws.all { it >= 150.seconds && it <= 300.seconds })
        assertTrue("T is re-drawn, not fixed", draws.toSet().size > 100)
    }
}
