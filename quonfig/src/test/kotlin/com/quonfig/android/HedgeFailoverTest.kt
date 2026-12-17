package com.quonfig.android

import com.quonfig.android.ScriptedHttpClient.Step
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The hedged primary/secondary fetch, failover and the auth class. Port of
 * sdk-swift `LoaderTests` failover cases and sdk-javascript `hedge.test.js` /
 * `failover-contract.test.js`, plus the ITD chaos failover scenarios f01-f04
 * as unit tests (plan section 11). Virtual time: the hedge delay is the
 * production 2s.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HedgeFailoverTest {
    private val primary = "https://primary.quonfig.com"
    private val secondary = "https://secondary.quonfig.com"

    private fun TestScope.loader(
        steps: Map<String, List<Step>>,
        urls: List<String> = listOf(primary, secondary),
        logs: CapturingLogSink = CapturingLogSink(),
    ): Pair<Loader, ScriptedHttpClient> {
        val client = ScriptedHttpClient(steps) { testScheduler.currentTime }
        val loader =
            Loader(
                sdkKey = "qf_pk_production_secret",
                context = sampleContext(),
                apiUrls = urls,
                client = client,
                userAgent = "test-agent",
                logSink = logs,
            )
        return loader to client
    }

    private fun ok(
        gen: Long = 1,
        value: Boolean = true,
        after: kotlin.time.Duration = 0.milliseconds,
    ) = Step.Respond(200, envelopeBody(gen, value), mapOf("ETag" to "e-$gen"), after)

    @Test
    fun defaultHedgeDelayIsTwoSeconds() {
        assertEquals(2.seconds, Loader.DEFAULT_HEDGE_DELAY)
    }

    // f01: a refused primary fails over at once, without waiting for the hedge delay.
    @Test
    fun f01RefusedPrimaryFailsOverImmediately() =
        runTest {
            val (loader, client) = loader(mapOf("primary" to listOf(Step.Fail(ConnectException("refused"))), "secondary" to listOf(ok())))
            val result = loader.load()
            assertFalse(result.notModified)
            assertEquals(1, result.envelope.meta.generation)
            assertEquals(0L, currentTime)
            assertEquals(listOf("primary", "secondary"), client.calls.map { it.leg })
        }

    // f02: a hung primary does not hold the cycle; the secondary fires at the hedge delay and wins.
    @Test
    fun f02HungPrimaryHedgesToSecondaryAtTwoSeconds() =
        runTest {
            val (loader, client) = loader(mapOf("primary" to listOf(Step.Hang), "secondary" to listOf(ok())))
            val result = loader.load()
            assertEquals(1, result.envelope.meta.generation)
            assertEquals(2000L, client.callsTo("secondary").single().startedAtMs)
            assertEquals(2000L, currentTime)
            assertEquals("the losing hung primary is cancelled", listOf("primary"), client.cancelled.toList())
        }

    // f03: a primary that would answer after 30s loses to the secondary; the cycle does not wait for it.
    @Test
    fun f03SlowPrimaryLosesToSecondary() =
        runTest {
            val (loader, client) = loader(mapOf("primary" to listOf(ok(gen = 9, after = 30.seconds)), "secondary" to listOf(ok(gen = 5))))
            val result = loader.load()
            assertEquals(5, result.envelope.meta.generation)
            assertTrue(currentTime < 4000)
            assertEquals(listOf("primary"), client.cancelled.toList())
        }

    // f04: no sticky failover. After a cycle the secondary rescued, the next cycle starts at the primary again.
    @Test
    fun f04EveryCycleStartsAtPrimary() =
        runTest {
            val (loader, client) =
                loader(
                    mapOf(
                        "primary" to listOf(Step.Fail(ConnectException("refused")), ok(gen = 2)),
                        "secondary" to listOf(ok(gen = 1)),
                    ),
                )
            assertEquals(
                1,
                loader
                    .load()
                    .envelope.meta.generation,
            )
            assertEquals(
                2,
                loader
                    .load()
                    .envelope.meta.generation,
            )
            assertEquals(listOf("primary", "secondary", "primary"), client.calls.map { it.leg })
        }

    @Test
    fun fastPrimaryNeverContactsSecondary() =
        runTest {
            val (loader, client) = loader(mapOf("primary" to listOf(ok(after = 100.milliseconds)), "secondary" to listOf(ok())))
            loader.load()
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(listOf("primary"), client.calls.map { it.leg })
        }

    @Test
    fun primaryIsNotCancelledByTheHedgeAndCanStillWin() =
        runTest {
            val (loader, client) =
                loader(
                    mapOf(
                        "primary" to listOf(ok(gen = 7, after = 2500.milliseconds)),
                        "secondary" to listOf(ok(gen = 3, after = 5.seconds)),
                    ),
                )
            val result = loader.load()
            assertEquals(7, result.envelope.meta.generation)
            assertEquals(2500L, currentTime)
            assertEquals(listOf("secondary"), client.cancelled.toList())
        }

    @Test
    fun threeUrlsHedgeOneAtATime() =
        runTest {
            val third = "https://url3.quonfig.com"
            val (loader, client) =
                loader(
                    mapOf("primary" to listOf(Step.Hang), "secondary" to listOf(Step.Hang), "url3" to listOf(ok())),
                    urls = listOf(primary, secondary, third),
                )
            loader.load()
            assertEquals(listOf(0L, 2000L, 4000L), client.calls.map { it.startedAtMs })
        }

    @Test
    fun allLegsFailingSurfacesAllUrlsFailedWithASummary() =
        runTest {
            val (loader, _) =
                loader(
                    mapOf("primary" to listOf(Step.Respond(503)), "secondary" to listOf(Step.Fail(ConnectException("Failed to connect")))),
                )
            try {
                loader.load()
                fail("expected failure")
            } catch (e: LoaderException.AllUrlsFailed) {
                assertTrue(e.message!!.isNotEmpty())
            }
            val summary = loader.lastFailureSummary
            assertEquals("primary=primary.quonfig.com:443: HTTP 503; secondary=secondary.quonfig.com:443: ConnectException", summary)
            assertTrue(loader.cycleHadFastFailure)
        }

    @Test
    fun failureSummaryNeverCarriesTheKeyOrTheContextUrl() =
        runTest {
            val (loader, _) = loader(mapOf("primary" to listOf(Step.Respond(500)), "secondary" to listOf(Step.Respond(502))))
            val message = runCatching { loader.load() }.exceptionOrNull()!!.message!!
            for (text in listOf(message, loader.lastFailureSummary!!)) {
                assertFalse(text, text.contains("secret"))
                assertFalse(text, text.contains("eval-with-context"))
            }
        }

    @Test
    fun successClearsTheFailureSummary() =
        runTest {
            val (loader, _) = loader(mapOf("primary" to listOf(Step.Respond(503), ok()), "secondary" to listOf(Step.Respond(503), ok())))
            runCatching { loader.load() }
            assertNotNull(loader.lastFailureSummary)
            loader.load()
            assertNull(loader.lastFailureSummary)
        }

    @Test
    fun aCycleOfOnlyTimeoutsHadNoFastFailure() =
        runTest {
            val (loader, _) =
                loader(
                    mapOf(
                        "primary" to listOf(Step.Fail(SocketTimeoutException("read timed out"), after = 10.seconds)),
                        "secondary" to listOf(Step.Fail(SocketTimeoutException("read timed out"), after = 10.seconds)),
                    ),
                )
            runCatching { loader.load() }
            assertFalse(loader.cycleHadFastFailure)
            assertEquals(
                "primary=primary.quonfig.com:443: SocketTimeoutException; secondary=secondary.quonfig.com:443: SocketTimeoutException",
                loader.lastFailureSummary,
            )
        }

    @Test
    fun undecodableBodyIsALegFailure() =
        runTest {
            val (loader, _) = loader(mapOf("primary" to listOf(Step.Respond(200, "not json")), "secondary" to listOf(ok(gen = 4))))
            assertEquals(
                4,
                loader
                    .load()
                    .envelope.meta.generation,
            )
            assertEquals(0L, currentTime)
        }

    // Auth class (Swift Loader.swift:401-403, plan section 7, R1)

    @Test
    fun primaryAuthRejectedAndSecondaryDownIsAuthRejected() =
        runTest {
            val (loader, _) = loader(mapOf("primary" to listOf(Step.Respond(401)), "secondary" to listOf(Step.Respond(503))))
            try {
                loader.loadForCurrentContext()
                fail("expected AuthRejected")
            } catch (e: AuthRejectedException) {
                assertEquals(401, e.status)
                assertEquals("primary.quonfig.com:443", e.host)
                assertFalse(e.everyLegRejected)
                assertEquals(listOf(LegStatus(0, 401), LegStatus(1, 503)), e.legs)
            }
        }

    @Test
    fun everyLegAuthClassIsEveryLegRejected() =
        runTest {
            for (status in listOf(401, 403, 404, 410)) {
                val (loader, _) = loader(mapOf("primary" to listOf(Step.Respond(status)), "secondary" to listOf(Step.Respond(403))))
                val e = runCatching { loader.loadForCurrentContext() }.exceptionOrNull()
                assertTrue("status $status: $e", e is AuthRejectedException && e.everyLegRejected)
            }
        }

    @Test
    fun primary503WithSecondary401IsTransientNotAuth() =
        runTest {
            val (loader, _) = loader(mapOf("primary" to listOf(Step.Respond(503)), "secondary" to listOf(Step.Respond(401))))
            val e = runCatching { loader.loadForCurrentContext() }.exceptionOrNull()
            assertTrue("$e", e is LoaderException.AllUrlsFailed)
        }

    @Test
    fun primaryRejectedButSecondaryAcceptsIsASuccess() =
        runTest {
            val (loader, _) = loader(mapOf("primary" to listOf(Step.Respond(401)), "secondary" to listOf(ok(gen = 3))))
            assertEquals(
                3,
                loader
                    .loadForCurrentContext()
                    .result.envelope.meta.generation,
            )
        }

    @Test
    fun anAcceptedLegThatFailedToDecodeIsNotAuthClass() =
        runTest {
            val (loader, _) = loader(mapOf("primary" to listOf(Step.Respond(401)), "secondary" to listOf(Step.Respond(200, "{"))))
            val e = runCatching { loader.loadForCurrentContext() }.exceptionOrNull()
            assertTrue("$e", e is LoaderException.AllUrlsFailed)
        }

    @Test
    fun loadRethrowsTheUnderlyingErrorForAuthRejection() =
        runTest {
            val (loader, _) = loader(mapOf("primary" to listOf(Step.Respond(401)), "secondary" to listOf(Step.Respond(401))))
            val e = runCatching { loader.load() }.exceptionOrNull()
            assertTrue("$e", e is LoaderException.AllUrlsFailed)
        }

    // Context capture and cancellation

    @Test
    fun theContextIsReadOnceBeforeTheFirstAwait() =
        runTest {
            val (loader, client) = loader(mapOf("primary" to listOf(Step.Hang), "secondary" to listOf(ok())))
            val original = loader.context
            val other = QuonfigContext.Builder().put("user", "key", "other").build()
            val load = async { loader.loadForCurrentContext() }
            runCurrent()
            loader.context = other
            val result = load.await()
            assertEquals(original, result.context)
            val segments =
                client.calls.map {
                    it.request.url
                        .substringAfter("eval-with-context/")
                        .substringBefore('?')
                }
            assertEquals("both legs carry the original context", 1, segments.toSet().size)
            assertEquals(original.encodedPathSegment(), segments.first())
        }

    @Test
    fun cancellingTheCallerCancelsEveryLeg() =
        runTest {
            val (loader, client) = loader(mapOf("primary" to listOf(Step.Hang), "secondary" to listOf(Step.Hang)))
            val load = async { loader.load() }
            advanceTimeBy(2500)
            runCurrent()
            load.cancel()
            runCurrent()
            assertEquals(setOf("primary", "secondary"), client.cancelled.toSet())
        }

    // A transport that throws CancellationException while its leg is still
    // active (an inner withTimeout, a cancelled future) is a failed leg, not a
    // silently vanished one: the cycle fails over at once and never hangs.
    @Test
    fun aStrayCancellationFromTheTransportFailsTheLegAndFailsOver() =
        runTest {
            val (loader, client) =
                loader(mapOf("primary" to listOf(Step.Fail(CancellationException("inner timeout"))), "secondary" to listOf(ok())))
            val result = withTimeout(60.seconds) { loader.load() }
            assertEquals(1, result.envelope.meta.generation)
            assertEquals("failed over at once, not at the hedge delay", 0L, currentTime)
            assertEquals(listOf("primary", "secondary"), client.calls.map { it.leg })
        }

    @Test
    fun aStrayCancellationOnTheLastLegDoesNotHangTheCycle() =
        runTest {
            val (loader, _) = loader(mapOf("primary" to listOf(Step.Fail(CancellationException("inner timeout")))), urls = listOf(primary))
            val e = runCatching { withTimeout(60.seconds) { loader.load() } }.exceptionOrNull()
            assertTrue("$e", e is LoaderException.AllUrlsFailed)
            assertEquals("primary=primary.quonfig.com:443: CancellationException", loader.lastFailureSummary)
        }

    @Test
    fun aSingleUrlFailingReportsThatLegOnly() =
        runTest {
            val (loader, client) = loader(mapOf("primary" to listOf(Step.Respond(503))), urls = listOf(primary))
            val e = runCatching { loader.load() }.exceptionOrNull()
            assertTrue("$e", e is LoaderException.AllUrlsFailed)
            assertEquals(1, client.calls.size)
            assertEquals("primary=primary.quonfig.com:443: HTTP 503", loader.lastFailureSummary)
        }
}
