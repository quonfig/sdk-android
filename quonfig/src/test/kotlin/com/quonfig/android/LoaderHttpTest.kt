package com.quonfig.android

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Loader over real sockets: URL shape, HTTP Basic auth, headers, the per-URL
 * ETag LRU, 304/204, case-insensitive ETag read, and cancellation of a hung
 * `HttpURLConnection` leg. Port of sdk-swift `LoaderTests.swift` with
 * MockWebServer in place of the mock `HTTPClient` (plan section 11).
 */
class LoaderHttpTest {
    private lateinit var server: MockWebServer
    private lateinit var secondaryServer: MockWebServer
    private val logs = CapturingLogSink()
    private val body = Fixtures.text("eval-with-context.response.json")

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        secondaryServer = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
        secondaryServer.shutdown()
    }

    private fun base(s: MockWebServer = server): String = s.url("/").toString()

    private fun loader(
        urls: List<String> = listOf(base()),
        context: QuonfigContext = sampleContext(),
        headers: () -> Map<String, String> = { emptyMap() },
        client: HttpClient = UrlConnectionHttpClient(),
        mode: CollectContextMode = CollectContextMode.PERIODIC_EXAMPLE,
    ) = Loader(
        sdkKey = "qf_pk_production_example",
        context = context,
        apiUrls = urls,
        collectContextMode = mode,
        customHeaders = headers,
        client = client,
        logSink = logs,
    )

    private fun ok(etag: String? = null): MockResponse =
        MockResponse().setResponseCode(200).setBody(body).also { if (etag != null) it.setHeader("ETag", etag) }

    private fun take(s: MockWebServer = server): RecordedRequest = s.takeRequest(5, TimeUnit.SECONDS)!!

    @Test
    fun requestUrlAuthAndHeaders() =
        runBlocking {
            server.enqueue(ok("etag-1"))
            loader().load()
            val req = take()
            assertEquals("GET", req.method)
            val path = req.path!!
            assertTrue(path, path.startsWith("/api/v2/configs/eval-with-context/"))
            assertTrue(path, path.endsWith("?collectContextMode=PERIODIC_EXAMPLE"))
            assertEquals(sampleContext().encodedPathSegment(), path.substringAfter("eval-with-context/").substringBefore('?'))
            // base64("1:qf_pk_production_example"); the server ignores the username.
            assertEquals("Basic MTpxZl9wa19wcm9kdWN0aW9uX2V4YW1wbGU=", req.getHeader("Authorization"))
            assertEquals("application/json", req.getHeader("Accept"))
            assertTrue(
                req.getHeader("User-Agent")!!,
                req.getHeader("User-Agent")!!.startsWith("Quonfig-Android/${QuonfigVersion.NAME} (Android "),
            )
            assertNull("no If-None-Match before an ETag is held", req.getHeader("If-None-Match"))
        }

    @Test
    fun collectContextModeIsSentAsItsWireName() =
        runBlocking {
            for (mode in CollectContextMode.entries) {
                server.enqueue(ok())
                loader(mode = mode).load()
                assertTrue(take().path!!.endsWith("?collectContextMode=${mode.name}"))
            }
        }

    @Test
    fun trailingSlashOnTheBaseIsTrimmed() =
        runBlocking {
            server.enqueue(ok())
            loader(urls = listOf(server.url("/").toString().trimEnd('/') + "/")).load()
            assertTrue(take().path!!.startsWith("/api/v2/"))
        }

    @Test
    fun customHeadersAreRecomputedPerRequest() =
        runBlocking {
            val n = AtomicInteger()
            server.enqueue(ok())
            server.enqueue(ok())
            val l = loader(headers = { mapOf("X-Proxy-Token" to "t${n.incrementAndGet()}") })
            l.load()
            l.load()
            assertEquals("t1", take().getHeader("X-Proxy-Token"))
            assertEquals("t2", take().getHeader("X-Proxy-Token"))
        }

    @Test
    fun encodedContextHasNoPlus() =
        runBlocking {
            server.enqueue(ok())
            loader(context = QuonfigContext.Builder().put("u", "k", ">>>>>>").build()).load()
            assertFalse(take().path!!.contains("+"))
        }

    @Test
    fun etagCapturedThenReplayedAnd304ReturnsCachedEnvelope() =
        runBlocking {
            server.enqueue(ok("9f8b3c1d"))
            server.enqueue(MockResponse().setResponseCode(304))
            val l = loader()
            val first = l.load()
            assertFalse(first.notModified)
            assertEquals(5, first.envelope.evaluations.size)
            val second = l.load()
            assertTrue(second.notModified)
            assertEquals(first.envelope, second.envelope)
            take()
            assertEquals("9f8b3c1d", take().getHeader("If-None-Match"))
        }

    @Test
    fun status204IsTreatedAsNotModified() =
        runBlocking {
            server.enqueue(ok("e1"))
            server.enqueue(MockResponse().setResponseCode(204))
            val l = loader()
            val first = l.load()
            val second = l.load()
            assertTrue(second.notModified)
            assertEquals(first.envelope, second.envelope)
        }

    @Test
    fun lowercaseEtagHeaderIsRead() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(200).setBody(body).setHeader("etag", "lower-etag"))
            server.enqueue(MockResponse().setResponseCode(304))
            val l = loader()
            l.load()
            assertTrue(l.load().notModified)
            take()
            assertEquals("lower-etag", take().getHeader("If-None-Match"))
        }

    @Test
    fun notModifiedWithoutACachedEntryFailsTheLeg() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(304))
            try {
                loader().load()
                fail("expected failure")
            } catch (e: LoaderException.AllUrlsFailed) {
                assertTrue(e.message!!, e.message!!.contains("not modified without a cached payload"))
            }
        }

    @Test
    fun notModifiedWithoutCacheFailsOverToTheSecondary() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(304))
            secondaryServer.enqueue(ok("s1"))
            val result = loader(urls = listOf(base(), base(secondaryServer))).load()
            assertFalse(result.notModified)
        }

    @Test
    fun missingEtagDropsTheCacheEntry() =
        runBlocking {
            server.enqueue(ok("e1"))
            server.enqueue(ok())
            server.enqueue(ok("e2"))
            val l = loader()
            repeat(3) { l.load() }
            take()
            assertEquals("e1", take().getHeader("If-None-Match"))
            assertNull("the entry was evicted when the ETag disappeared", take().getHeader("If-None-Match"))
            assertEquals(1, l.cacheCount)
        }

    @Test
    fun etagIsOnlyReplayedToTheUrlThatMintedIt() =
        runBlocking {
            server.enqueue(ok("alice-etag"))
            server.enqueue(ok("bob-etag"))
            server.enqueue(MockResponse().setResponseCode(304))
            val l = loader()
            val alice = l.load()
            l.context = QuonfigContext.Builder().put("user", "key", "bob").build()
            l.load()
            l.context = sampleContext()
            val again = l.load()
            take()
            assertNull("a new context URL never replays another URL's ETag", take().getHeader("If-None-Match"))
            assertEquals("alice-etag", take().getHeader("If-None-Match"))
            assertTrue(again.notModified)
            assertEquals("a 304 returns the envelope cached for this context", alice.envelope, again.envelope)
        }

    @Test
    fun etagCacheIsALruOfSixteenUrls() =
        runBlocking {
            val l = loader()
            for (i in 0 until 20) {
                server.enqueue(ok("e$i"))
                l.context = QuonfigContext.Builder().put("user", "key", "u$i").build()
                l.load()
            }
            assertEquals(16, l.cacheCount)
            // u0 was evicted (oldest); u19 is still cached.
            server.enqueue(ok("again"))
            l.context = QuonfigContext.Builder().put("user", "key", "u0").build()
            l.load()
            server.enqueue(MockResponse().setResponseCode(304))
            l.context = QuonfigContext.Builder().put("user", "key", "u19").build()
            l.load()
            repeat(20) { take() }
            assertNull(take().getHeader("If-None-Match"))
            assertEquals("e19", take().getHeader("If-None-Match"))
        }

    @Test
    fun non2xxFailsWithTheStatus() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(503))
            val l = loader()
            try {
                l.load()
                fail("expected failure")
            } catch (e: LoaderException.AllUrlsFailed) {
                assertTrue(e.message!!, e.message!!.contains("503"))
            }
        }

    @Test
    fun malformedEntriesAreDroppedAndWarnedOncePerKey() =
        runBlocking {
            val partial =
                """{"evaluations":{"good":{"value":{"type":"bool","value":true},""" +
                    """"configId":"c","configType":"config","valueType":"bool"},""" +
                    """"bad":{"value":"nope"}},"meta":{"version":"v","environment":"production"}}"""
            server.enqueue(MockResponse().setBody(partial))
            server.enqueue(MockResponse().setBody(partial))
            val l = loader()
            val result = l.load()
            l.load()
            assertEquals(setOf("good"), result.envelope.evaluations.keys)
            assertEquals(logs.all(), 1, logs.count(QuonfigLogLevel.WARN, "\"bad\""))
        }

    @Test
    fun hungPrimaryConnectionIsCancelledWhenTheSecondaryWins() =
        runBlocking {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            secondaryServer.enqueue(ok())
            val l =
                Loader(
                    sdkKey = "k",
                    context = sampleContext(),
                    apiUrls = listOf(base(), base(secondaryServer)),
                    client = UrlConnectionHttpClient(),
                    logSink = logs,
                    hedgeDelay = 200.milliseconds,
                )
            val started = System.nanoTime()
            l.load()
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("hedged to the secondary well before the 10s read timeout (took ${tookMs}ms)", tookMs < 3000)
            assertEquals(1, server.requestCount)
            assertEquals(1, secondaryServer.requestCount)
        }

    @Test
    fun callTimeoutBoundsASlowDripBody() =
        runBlocking {
            // A body that trickles one byte per 100ms never trips the read timeout; the overall call timeout must.
            server.enqueue(ok().throttleBody(1, 100, TimeUnit.MILLISECONDS))
            val client = UrlConnectionHttpClient(connectTimeout = 2.seconds, readTimeout = 2.seconds, callTimeout = 500.milliseconds)
            val l = loader(client = client)
            val started = System.nanoTime()
            val e = runCatching { l.load() }.exceptionOrNull()
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("$e", e is LoaderException.AllUrlsFailed)
            assertTrue("took ${tookMs}ms", tookMs < 3000)
            assertFalse("a call timeout is a hang, not a fast failure", l.cycleHadFastFailure)
            assertTrue(l.lastFailureSummary!!, l.lastFailureSummary!!.contains("CallTimeoutException"))
        }

    @Test
    fun refusedConnectionIsAFastFailure() =
        runBlocking {
            val dead = MockWebServer().apply { start() }
            val deadUrl = base(dead)
            dead.shutdown()
            server.enqueue(ok())
            val result = loader(urls = listOf(deadUrl, base())).load()
            assertFalse(result.notModified)
        }

    @Test
    fun authHeaderValueMatchesStandardBase64() {
        for (key in listOf("", "a", "ab", "abc", "qf_pk_production_123?>~")) {
            val expected =
                "Basic " +
                    java.util.Base64
                        .getEncoder()
                        .encodeToString("1:$key".toByteArray())
            assertEquals(expected, authHeaderValue(key))
        }
    }

    @Test
    fun apiUrlsResolveFromDomainOrExplicitList() {
        assertEquals(
            listOf("https://primary.quonfig.com", "https://secondary.quonfig.com"),
            resolveApiUrls(domain = "quonfig.com", apiUrls = null),
        )
        assertEquals(
            listOf("https://primary.quonfig-staging.com", "https://secondary.quonfig-staging.com"),
            resolveApiUrls(domain = "quonfig-staging.com", apiUrls = null),
        )
        assertEquals(listOf("https://primary.quonfig.com", "https://secondary.quonfig.com"), resolveApiUrls(domain = "", apiUrls = null))
        assertEquals(listOf("http://localhost:6550"), resolveApiUrls(domain = "quonfig.com", apiUrls = listOf("http://localhost:6550/")))
        assertEquals("https://telemetry.quonfig.com", resolveTelemetryUrl(domain = "quonfig.com", telemetryUrl = null))
        assertEquals("http://t.local", resolveTelemetryUrl(domain = "quonfig.com", telemetryUrl = "http://t.local/"))
    }
}
