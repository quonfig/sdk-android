package com.quonfig.android

import com.quonfig.android.ScriptedHttpClient.Step
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Fail-by-default init (plan section 8). Port of sdk-swift
 * `InitFailureTests.swift` (design doc 2026-10-05, decisions D1-D4), under
 * virtual time: initTimeout, hedge delay and backoff are real values, and the
 * assertions read `currentTime`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InitFailureTest {
    private val primary = "https://primary.quonfig.com"
    private val secondary = "https://secondary.quonfig.com"
    private val sdkKey = "qf_pk_test_secret"
    private val ctx = QuonfigContext.Builder().put("user", "key", "u_1").build()

    private fun body(value: String) =
        """{"evaluations":{"greeting":{"value":{"type":"string","value":"$value"},"configId":"c1",""" +
            """"configType":"config","valueType":"string","reason":"STATIC"}},""" +
            """"meta":{"version":"1","environment":"production"}}"""

    private val live = Step.Respond(200, body("live"))
    private val offline = Step.Fail(ConnectException("refused"))

    private fun slowOk(after: Duration) = Step.Respond(200, body("live"), after = after)

    private fun timeoutAfter(after: Duration) = Step.Fail(SocketTimeoutException("read timed out"), after)

    /** Long enough that no new attempt starts before the deadline (sdk-swift `sleepThroughDeadline`). */
    private val sleepThroughDeadline: (Int) -> Duration = { 30.seconds }

    private fun options(
        urls: List<String> = listOf(primary),
        logs: CapturingLogSink? = null,
        key: String = sdkKey,
    ) = QuonfigOptions
        .Builder(key)
        .apiUrls(urls)
        .pollInterval(Duration.ZERO)
        .logSink(logs)
        .build()

    private fun seeded(): InMemoryPersistence =
        InMemoryPersistence().apply {
            save(EnvelopeDecoder.decode(body("cached")).envelope, Quonfig.envKey(options()), ContextFingerprintFn.DEFAULT.fingerprint(ctx))
        }

    private suspend fun TestScope.make(
        client: HttpClient,
        mode: OnInitFailure = OnInitFailure.FAIL,
        persistence: InMemoryPersistence = InMemoryPersistence(),
        initTimeout: Duration = 300.milliseconds,
        logs: CapturingLogSink = CapturingLogSink(),
        backoff: (Int) -> Duration = { 10.milliseconds },
        urls: List<String> = listOf(primary),
        now: (() -> Long)? = null,
        ioContext: CoroutineContext = EmptyCoroutineContext,
    ): Quonfig {
        val opts = options(urls, logs)
        val loader = Loader(sdkKey, ctx, urls, client = client, userAgent = "test", logSink = logs)
        return Quonfig.make(
            options = opts,
            context = ctx,
            loader = loader,
            persistence = persistence,
            onInitFailure = mode,
            initTimeout = initTimeout,
            initRetryBackoff = backoff,
            now = now ?: { testScheduler.currentTime },
            coroutineContext = backgroundScope.coroutineContext,
            // The cache read stays on the test scheduler, so virtual time covers all of init.
            ioContext = ioContext,
        )
    }

    private inline fun <reified T : QuonfigInitException> expectInitError(body: () -> Quonfig) {
        try {
            val q = body()
            fail("expected ${T::class.simpleName}; resolved with source=${q.source}")
        } catch (e: QuonfigInitException) {
            assertTrue("expected ${T::class.simpleName}, got $e", e is T)
        }
    }

    // FAIL (the default)

    @Test
    fun defaultModeThrowsWithNoCacheAndNoNetwork() =
        runTest {
            val client = HandlerHttpClient { _, _ -> offline }
            val loader = Loader(sdkKey, ctx, listOf(primary), client = client, userAgent = "test", logSink = CapturingLogSink())
            expectInitError<QuonfigInitException.Unavailable> {
                Quonfig.make(
                    options = options(),
                    context = ctx,
                    loader = loader,
                    persistence = InMemoryPersistence(),
                    initRetryBackoff = sleepThroughDeadline,
                    now = { testScheduler.currentTime },
                    coroutineContext = backgroundScope.coroutineContext,
                )
            }
            assertEquals("default initTimeout is 5s", 5_000, currentTime)
        }

    @Test
    fun failLogsErrorWithHostsAndOptionsAndNeverTheKey() =
        runTest {
            val logs = CapturingLogSink()
            expectInitError<QuonfigInitException.Unavailable> {
                make(HandlerHttpClient { _, _ -> offline }, logs = logs, backoff = sleepThroughDeadline)
            }
            val err = logs.lines.single { it.first == QuonfigLogLevel.ERROR }.second
            assertTrue(
                err,
                err.startsWith("[quonfig] init FAILED: no config after 0.3s. primary=primary.quonfig.com:443: ConnectException."),
            )
            assertTrue(err, err.contains("onInitFailure=fail: raising QuonfigInitException. Options: onInitFailure=wait to keep waiting"))
            assertEquals(
                logs.all(),
                1,
                logs.count(QuonfigLogLevel.WARN, "[quonfig] init: config not loaded yet, retrying until initTimeout (0.3s)."),
            )
            assertEquals(1, logs.count(QuonfigLogLevel.DEBUG, "[quonfig] init: fetching config (initTimeout=0.3s, onInitFailure=fail)"))
            assertFalse("the SDK key is never logged", logs.all().contains(sdkKey))
        }

    @Test
    fun failOnHangThrowsTimeoutAtTheBound() =
        runTest {
            expectInitError<QuonfigInitException.Timeout> {
                make(HandlerHttpClient { _, _ -> Step.Hang }, initTimeout = 5.seconds)
            }
            assertEquals(5_000, currentTime)
        }

    @Test
    fun failRetriesWithinTheTimeout() =
        runTest {
            val client = HandlerHttpClient { _, n -> if (n < 3) offline else live }
            val q = make(client, initTimeout = 2.seconds)
            assertEquals(3, client.count)
            assertEquals(QuonfigConfigSource.NETWORK, q.source)
            assertTrue(q.isReady)
            assertEquals("live", q.string("greeting", "code"))
            q.shutdown()
        }

    @Test
    fun failOnRejectedKeyThrowsUnauthorizedImmediately() =
        runTest {
            val logs = CapturingLogSink()
            expectInitError<QuonfigInitException.Unauthorized> {
                make(HandlerHttpClient { _, _ -> Step.Respond(401) }, initTimeout = 5.seconds, logs = logs)
            }
            assertEquals(0, currentTime)
            assertEquals(
                logs.all(),
                1,
                logs.count(
                    QuonfigLogLevel.ERROR,
                    "[quonfig] init FAILED: SDK key rejected (401) by primary.quonfig.com:443. " +
                        "Check the key and environment. onInitFailure=fail: raising now.",
                ),
            )
        }

    @Test
    fun failThrowCancelsAnAttemptStillInFlight() =
        runTest {
            // The one attempt is still in flight at the deadline; it would land at 1s.
            val client = HandlerHttpClient { _, _ -> slowOk(1.seconds) }
            val persistence = InMemoryPersistence()
            expectInitError<QuonfigInitException.Timeout> {
                make(client, persistence = persistence, initTimeout = 300.milliseconds, backoff = { 1.seconds })
            }
            advanceTimeBy(5.seconds)
            assertEquals("no attempt starts after the throw", 1, client.count)
            assertTrue("the in-flight attempt must not land after the throw", persistence.entries.isEmpty())
        }

    @Test
    fun cacheSaveRunsOnTheIoContext() =
        runTest {
            val marker = ThreadLocal<String?>()
            var savedOn: String? = "never saved"
            val persistence =
                object : PersistenceStore {
                    override fun load(
                        envKey: String,
                        fingerprint: String,
                    ): EvalEnvelope? = null

                    override fun save(
                        envelope: EvalEnvelope,
                        envKey: String,
                        fingerprint: String,
                    ) {
                        savedOn = marker.get()
                    }
                }
            val opts = options()
            val loader = Loader(sdkKey, ctx, listOf(primary), client = HandlerHttpClient { _, _ -> live }, userAgent = "test")
            val q =
                Quonfig.make(
                    options = opts,
                    context = ctx,
                    loader = loader,
                    persistence = persistence,
                    now = { testScheduler.currentTime },
                    coroutineContext = backgroundScope.coroutineContext,
                    ioContext = marker.asContextElement("io"),
                )
            assertEquals("io", savedOn)
            q.shutdown()
        }

    @Test
    fun markDegradedAfterANetworkConfigLandedIsIgnored() {
        // The init timeout fired while an attempt was in flight; the attempt
        // landed before init marked the client degraded.
        val logs = CapturingLogSink()
        var t = 0L
        val state = InitState({ t }, logs)
        state.networkApplied("1")
        state.markDegraded()
        assertFalse(state.isDegraded)
        t = 60_000
        state.backgroundFailure("offline")
        state.networkApplied("2")
        assertEquals(logs.all(), 0, logs.lines.size)
    }

    @Test
    fun emptyApiUrlsIsRejected() {
        try {
            QuonfigOptions.Builder(sdkKey).apiUrls(emptyList())
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun aCachedCopyCountsAsConfigUnderFail() =
        runTest {
            val logs = CapturingLogSink()
            val q = make(HandlerHttpClient { _, _ -> offline }, persistence = seeded(), logs = logs)
            assertEquals(QuonfigConfigSource.CACHE, q.source)
            assertTrue(q.isReady)
            assertEquals("cached", q.string("greeting", "code"))
            assertEquals(logs.all(), 1, logs.count(QuonfigLogLevel.WARN, "onInitFailure=fail: STARTING ON cached config"))
            q.shutdown()
        }

    @Test
    fun rejectedKeyWithCacheStartsOnCacheAtOnce() =
        runTest {
            val logs = CapturingLogSink()
            val q =
                make(HandlerHttpClient { _, _ -> Step.Respond(401) }, persistence = seeded(), initTimeout = 5.seconds, logs = logs)
            assertEquals(0, currentTime)
            assertEquals(QuonfigConfigSource.CACHE, q.source)
            assertEquals(
                logs.all(),
                1,
                logs.count(
                    QuonfigLogLevel.WARN,
                    "[quonfig] init: SDK key rejected (401) by primary.quonfig.com:443. onInitFailure=fail: STARTING ON cached config",
                ),
            )
            q.shutdown()
        }

    @Test
    fun missingSdkKeyThrows() =
        runTest {
            val client = HandlerHttpClient { _, _ -> live }
            val loader = Loader("", ctx, listOf(primary), client = client, userAgent = "test")
            expectInitError<QuonfigInitException.MissingSdkKey> {
                Quonfig.make(options(key = " "), ctx, loader, null, coroutineContext = backgroundScope.coroutineContext)
            }
            assertEquals(0, client.count)
        }

    @Test
    fun progressWarnsEveryFiveSecondsUntilTheTimeout() =
        runTest {
            val logs = CapturingLogSink()
            expectInitError<QuonfigInitException.Unavailable> {
                make(HandlerHttpClient { _, _ -> offline }, initTimeout = 12.seconds, logs = logs, backoff = { 1.seconds })
            }
            assertEquals(logs.all(), 2, logs.count(QuonfigLogLevel.WARN, "[quonfig] init: still waiting for config ("))
            assertEquals(logs.all(), 1, logs.count(QuonfigLogLevel.WARN, "still waiting for config (5.0s elapsed of 12s, attempt 6)."))
        }

    @Test
    fun singleExplicitApiUrlWarnsOnce() =
        runTest {
            val one = CapturingLogSink()
            make(HandlerHttpClient { _, _ -> live }, logs = one).shutdown()
            assertEquals(
                1,
                one.count(
                    QuonfigLogLevel.WARN,
                    "[quonfig] explicit apiURLs disables automatic failover to the secondary; " +
                        "pass both primary and secondary URLs to keep it",
                ),
            )
            val two = CapturingLogSink()
            make(HandlerHttpClient { _, _ -> live }, logs = two, urls = listOf(primary, secondary)).shutdown()
            assertEquals(0, two.count(QuonfigLogLevel.WARN, "explicit apiURLs"))
        }

    // CONTINUE

    @Test
    fun continueWithoutCacheStartsOnDefaultsThenHeals() =
        runTest {
            val logs = CapturingLogSink()
            val client = HandlerHttpClient { _, _ -> offline }
            val q = make(client, mode = OnInitFailure.CONTINUE, logs = logs)
            assertEquals(QuonfigConfigSource.DEFAULTS, q.source)
            assertFalse(q.isReady)
            assertEquals("code", q.string("greeting", "code"))
            assertEquals(logs.all(), 1, logs.count(QuonfigLogLevel.WARN, "onInitFailure=continue: STARTING ON CODE DEFAULTS."))

            val ready = async { q.waitForReady() }
            client.handler = { _, _ -> live }
            q.refreshForTesting() // the poll the lifecycle would fire
            ready.await()
            assertTrue(q.isReady)
            assertEquals(QuonfigConfigSource.NETWORK, q.source)
            assertEquals("live", q.string("greeting", "code"))
            assertEquals(logs.all(), 1, logs.count(QuonfigLogLevel.INFO, "[quonfig] init recovered: config loaded after"))
            q.shutdown()
        }

    @Test
    fun continueWithCacheReturnsImmediately() =
        runTest {
            val q =
                make(
                    HandlerHttpClient {
                        _,
                        _,
                        ->
                        Step.Hang
                    },
                    mode = OnInitFailure.CONTINUE,
                    persistence = seeded(),
                    initTimeout = 5.seconds,
                )
            assertEquals(0, currentTime)
            assertEquals(QuonfigConfigSource.CACHE, q.source)
            assertEquals("cached", q.string("greeting", "code"))
            q.shutdown()
        }

    @Test
    fun continueOnRejectedKeyWithNoCacheStartsOnDefaultsAtOnce() =
        runTest {
            val q = make(HandlerHttpClient { _, _ -> Step.Respond(403) }, mode = OnInitFailure.CONTINUE, initTimeout = 5.seconds)
            assertEquals(0, currentTime)
            assertEquals(QuonfigConfigSource.DEFAULTS, q.source)
            q.shutdown()
        }

    @Test
    fun backgroundRetryWarnIsThrottled() =
        runTest {
            var clock = 1_000_000L
            val logs = CapturingLogSink()
            val q = make(HandlerHttpClient { _, _ -> offline }, mode = OnInitFailure.CONTINUE, logs = logs, now = { clock })
            q.refreshForTesting()
            clock += 10_000
            q.refreshForTesting()
            assertEquals(logs.all(), 1, logs.count(QuonfigLogLevel.WARN, "[quonfig] still not connected to Quonfig delivery"))
            clock += 25_000
            q.refreshForTesting()
            assertEquals(logs.all(), 2, logs.count(QuonfigLogLevel.WARN, "still not connected to Quonfig delivery"))
            q.shutdown()
        }

    @Test
    fun waitForReadyIsCancellable() =
        runTest {
            val q = make(HandlerHttpClient { _, _ -> offline }, mode = OnInitFailure.CONTINUE, initTimeout = 50.milliseconds)
            val waiter = async { q.waitForReady() }
            runCurrent()
            assertFalse(waiter.isCompleted)
            waiter.cancel()
            runCurrent()
            assertTrue(waiter.isCancelled)
            assertFalse(q.isReady)
            q.shutdown()
        }

    @Test
    fun shutdownCancelsInFlightContinueModeInitAttempt() =
        runTest {
            val persistence = InMemoryPersistence()
            val q =
                make(
                    HandlerHttpClient { _, _ -> slowOk(250.milliseconds) },
                    mode = OnInitFailure.CONTINUE,
                    persistence = persistence,
                    initTimeout = 50.milliseconds,
                )
            assertEquals(QuonfigConfigSource.DEFAULTS, q.source)
            q.shutdown()
            advanceTimeBy(1.seconds)
            assertFalse("an init attempt landed a config after shutdown()", q.isReady)
            assertEquals(QuonfigConfigSource.DEFAULTS, q.source)
            assertTrue("nothing persisted after shutdown()", persistence.entries.isEmpty())
        }

    @Test
    fun shutdownCancelsContinueWithCacheBackgroundFetch() =
        runTest {
            val q =
                make(
                    HandlerHttpClient { _, _ -> slowOk(250.milliseconds) },
                    mode = OnInitFailure.CONTINUE,
                    persistence = seeded(),
                    initTimeout = 5.seconds,
                )
            assertEquals(QuonfigConfigSource.CACHE, q.source)
            q.shutdown()
            advanceTimeBy(1.seconds)
            assertEquals("cached", q.string("greeting", "code"))
            assertEquals(QuonfigConfigSource.CACHE, q.source)
        }

    // WAIT

    @Test
    fun waitBlocksPastTheTimeoutUntilConfigArrives() =
        runTest {
            val logs = CapturingLogSink()
            val client = HandlerHttpClient { _, _ -> offline }
            val pending = async { make(client, mode = OnInitFailure.WAIT, initTimeout = 100.milliseconds, logs = logs) }
            advanceTimeBy(400.milliseconds)
            runCurrent()
            assertFalse(pending.isCompleted)
            assertEquals(
                logs.all(),
                1,
                logs.count(QuonfigLogLevel.WARN, "[quonfig] init: no config after 0.1s. onInitFailure=wait: still blocking startup"),
            )
            client.handler = { _, _ -> live }
            val q = pending.await()
            assertEquals(QuonfigConfigSource.NETWORK, q.source)
            assertEquals("live", q.string("greeting", "code"))
            q.shutdown()
        }

    @Test
    fun waitKeepsRetryingOnRejectedKey() =
        runTest {
            val logs = CapturingLogSink()
            val client = HandlerHttpClient { _, n -> if (n < 4) Step.Respond(403) else live }
            val q = make(client, mode = OnInitFailure.WAIT, initTimeout = 50.milliseconds, logs = logs)
            assertEquals(4, client.count)
            assertEquals(QuonfigConfigSource.NETWORK, q.source)
            assertEquals(
                logs.all(),
                1,
                logs.count(
                    QuonfigLogLevel.WARN,
                    "[quonfig] init: SDK key rejected (403) by primary.quonfig.com:443. " +
                        "Check the key and environment. onInitFailure=wait: retrying.",
                ),
            )
            q.shutdown()
        }

    @Test
    fun waitWithCacheStartsOnCacheAtTheTimeout() =
        runTest {
            val q = make(HandlerHttpClient { _, _ -> offline }, mode = OnInitFailure.WAIT, persistence = seeded())
            assertEquals(300, currentTime)
            assertEquals(QuonfigConfigSource.CACHE, q.source)
            q.shutdown()
        }

    @Test
    fun cancellingAWaitInitStopsItsRetries() =
        runTest {
            val client = HandlerHttpClient { _, _ -> offline }
            val pending = async { make(client, mode = OnInitFailure.WAIT, backoff = { 1.seconds }) }
            advanceTimeBy(3.seconds)
            pending.cancel()
            runCurrent()
            try {
                pending.await()
                fail("expected cancellation")
            } catch (e: CancellationException) {
                // expected
            }
            val after = client.count
            advanceTimeBy(60.seconds)
            assertEquals(after, client.count)
        }

    // Conformance (decisions D1-D3)

    @Test
    fun hungPrimaryIsHedgedToSecondaryBeforeInitTimeout() =
        runTest {
            val client = HandlerHttpClient { leg, _ -> if (leg == "primary") Step.Hang else live }
            val q = make(client, initTimeout = 5.seconds, urls = listOf(primary, secondary))
            assertEquals("the secondary fires at the 2s hedge delay", 2_000, currentTime)
            assertEquals(QuonfigConfigSource.NETWORK, q.source)
            assertEquals("live", q.string("greeting", "code"))
            assertEquals(1, client.count("secondary"))
            q.shutdown()
        }

    @Test
    fun primaryAuthWithSecondaryErrorIsNotUnauthorized() =
        runTest {
            val client = HandlerHttpClient { leg, _ -> Step.Respond(if (leg == "primary") 401 else 503) }
            expectInitError<QuonfigInitException.Unavailable> {
                make(client, urls = listOf(primary, secondary), backoff = sleepThroughDeadline)
            }
        }

    @Test
    fun allLegsAuthClassIsUnauthorizedImmediately() =
        runTest {
            val client = HandlerHttpClient { leg, _ -> Step.Respond(if (leg == "primary") 401 else 410) }
            expectInitError<QuonfigInitException.Unauthorized> {
                make(client, initTimeout = 5.seconds, urls = listOf(primary, secondary))
            }
            assertEquals(0, currentTime)
        }

    @Test
    fun fastFailureThenHangIsTimeout() =
        runTest {
            expectInitError<QuonfigInitException.Timeout> {
                make(HandlerHttpClient { _, n -> if (n == 1) offline else Step.Hang })
            }
        }

    @Test
    fun hangThenFastFailureIsUnavailable() =
        runTest {
            expectInitError<QuonfigInitException.Unavailable> {
                make(
                    HandlerHttpClient { _, n -> if (n == 1) timeoutAfter(100.milliseconds) else offline },
                    initTimeout = 1.seconds,
                    backoff = { n -> if (n == 1) 10.milliseconds else 30.seconds },
                )
            }
        }

    @Test
    fun everyAttemptTimingOutIsTimeout() =
        runTest {
            expectInitError<QuonfigInitException.Timeout> {
                make(HandlerHttpClient { _, _ -> timeoutAfter(50.milliseconds) })
            }
        }

    @Test
    fun zeroInitTimeoutRunsOneAttemptThatCanSucceed() =
        runTest {
            val q = make(HandlerHttpClient { _, _ -> slowOk(100.milliseconds) }, initTimeout = Duration.ZERO)
            assertEquals(QuonfigConfigSource.NETWORK, q.source)
            assertEquals("live", q.string("greeting", "code"))
            q.shutdown()
        }

    @Test
    fun zeroInitTimeoutFailRunsExactlyOneAttempt() =
        runTest {
            val logs = CapturingLogSink()
            val client = HandlerHttpClient { _, _ -> offline }
            expectInitError<QuonfigInitException.Unavailable> { make(client, initTimeout = Duration.ZERO, logs = logs) }
            assertEquals(1, client.count)
            assertEquals(1, logs.count(QuonfigLogLevel.DEBUG, "(initTimeout=0s, onInitFailure=fail)"))
        }

    @Test
    fun negativeInitTimeoutRunsOneAttemptThenContinues() =
        runTest {
            val client = HandlerHttpClient { _, _ -> Step.Fail(ConnectException("refused"), 50.milliseconds) }
            val q = make(client, mode = OnInitFailure.CONTINUE, initTimeout = (-1).seconds)
            assertEquals(1, client.count)
            assertEquals(50, currentTime)
            assertEquals(QuonfigConfigSource.DEFAULTS, q.source)
            q.shutdown()
        }

    @Test
    fun zeroInitTimeoutWaitKeepsRetrying() =
        runTest {
            val client = HandlerHttpClient { _, n -> if (n < 3) offline else live }
            val q = make(client, mode = OnInitFailure.WAIT, initTimeout = Duration.ZERO)
            assertEquals(3, client.count)
            assertEquals(QuonfigConfigSource.NETWORK, q.source)
            q.shutdown()
        }

    @Test
    fun infiniteInitTimeoutHasNoDeadline() =
        runTest {
            val logs = CapturingLogSink()
            val client = HandlerHttpClient { _, n -> if (n <= 20) offline else live }
            val q = make(client, initTimeout = Duration.INFINITE, logs = logs, backoff = { 10.seconds })
            assertEquals(21, client.count)
            assertEquals(200_000, currentTime)
            assertEquals(QuonfigConfigSource.NETWORK, q.source)
            assertEquals(1, logs.count(QuonfigLogLevel.DEBUG, "(initTimeout=none, onInitFailure=fail)"))
            q.shutdown()
        }

    // Surface

    @Test
    fun backoffIsJitteredAndCapped() {
        val random = Random(42)
        for (attempt in 1..40) {
            val d = InitRetry.backoff(attempt, random)
            assertTrue(d <= 30.seconds)
            assertTrue(d > Duration.ZERO)
        }
        for (i in 0 until 50) {
            val first = InitRetry.backoff(1, random).inWholeMilliseconds
            assertTrue("$first", first in 400..600)
            val third = InitRetry.backoff(3, random).inWholeMilliseconds
            assertTrue("$third", third in 1600..2400)
        }
    }

    @Test
    fun timeoutAndElapsedFormatting() {
        assertEquals("5s", formatTimeoutSetting(5.seconds))
        assertEquals("0.3s", formatTimeoutSetting(300.milliseconds))
        assertEquals("0s", formatTimeoutSetting((-1).seconds))
        assertEquals("none", formatTimeoutSetting(Duration.INFINITE))
        assertEquals("5.0s", formatElapsed(5_000))
        assertEquals("5m30s", formatElapsed(330_000))
    }

    @Test
    fun modeLogNames() {
        assertEquals(listOf("fail", "wait", "continue"), OnInitFailure.values().map { it.logName })
    }
}
