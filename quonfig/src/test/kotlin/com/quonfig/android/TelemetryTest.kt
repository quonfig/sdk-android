package com.quonfig.android

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Evaluation-summary telemetry (plan section 10): the aggregator, the wire
 * body (Swift's `telemetry-post.body.json` with an INT reason, `clientName`
 * `android`, D17 A), the `selectedValue` shapes (D18 A), what counts as an
 * exposure (D19 A), and how the client wires it in (flush, shutdown, options).
 */
class TelemetryTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun TelemetryFixture.onlyBody(): JSONObject {
        assertEquals(1, stub.postCount)
        return JSONObject(stub.body(0))
    }

    private fun JSONObject.keyNames(): Set<String> = keys().asSequence().toSet()

    /** A JSON graph as plain values, for order-insensitive comparison. */
    private fun plain(v: Any?): Any? =
        when (v) {
            is JSONObject -> v.keyNames().associateWith { plain(v.get(it)) }
            is org.json.JSONArray -> (0 until v.length()).map { plain(v.get(it)) }
            is Number -> v.toLong()
            else -> v
        }

    private fun JSONObject.summaries() =
        getJSONArray("events")
            .getJSONObject(0)
            .getJSONObject("summaries")
            .getJSONArray("summaries")

    // Wire body

    @Test
    fun wireBodyMatchesTheFixture() =
        runTest {
            var clock = 1_749_340_800_000L
            val stub = TelemetryStub()
            val reporter =
                TelemetryReporter(
                    postUrl = TEST_TELEMETRY_POST_URL,
                    sdkKey = TEST_SDK_KEY,
                    userAgent = "test-agent",
                    client = stub,
                    instanceHash = "b7e6f0c2-8a14-4f3d-9c5e-1d2a3b4c5d6e",
                    clientVersion = "0.0.1",
                    queueStore = FileTelemetryQueueStore(tmp.newFolder()),
                    logSink = CapturingLogSink(),
                    now = { clock },
                )
            val store =
                storeWith(
                    mapOf(
                        "new-checkout" to
                            eval(
                                "bool",
                                JsonValue.Bool(true),
                                reason = EvaluationReason.STATIC,
                                configId = "cfg_01HZX9K2QJ4RM8N3VP7T6WAB",
                                configType = "feature_flag",
                            ),
                        "button-color" to
                            eval(
                                "string",
                                JsonValue.Str("green"),
                                reason = EvaluationReason.TARGETING_MATCH,
                                ruleIndex = 0,
                                configId = "cfg_01HZX9K3RM5SN9P4WQ8U7XBC",
                                configType = "config",
                            ),
                    ),
                )
            store.exposureRecorder = reporter::record
            repeat(17) { store.isEnabled("new-checkout") }
            repeat(4) { store.string("button-color", "x") }
            clock += 30_000
            reporter.tick()

            val expected = JSONObject(Fixtures.text("telemetry-post.body.json"))
            val actual = JSONObject(stub.body(0))
            assertEquals(plain(expected), plain(actual))
            // Absent indexes are omitted, never null; reason is the INT code.
            assertFalse(stub.body(0).contains("null"))
            assertFalse(stub.body(0).contains("configRowIndex"))
            assertFalse(stub.body(0).contains("conditionalValueIndex"))
            // Summaries keep first-seen order, so the bytes are deterministic.
            assertTrue(stub.body(0).indexOf("new-checkout") < stub.body(0).indexOf("button-color"))
        }

    @Test
    fun postHeadersAndUrl() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            f.record("A")
            f.reporter.tick()
            val req = f.stub.requests.single()
            assertEquals("POST", req.method)
            assertEquals(TEST_TELEMETRY_POST_URL, req.url)
            assertEquals(authHeaderValue(TEST_SDK_KEY), req.headers["Authorization"])
            assertEquals("test-agent", req.headers["User-Agent"])
            assertEquals("application/json", req.headers["Content-Type"])
            assertEquals("application/json", req.headers["Accept"])
            val body = JSONObject(f.stub.body(0))
            assertEquals("android", body.getString("clientName"))
            assertEquals("0.1.0", body.getString("clientVersion"))
            assertEquals("test-instance", body.getString("instanceHash"))
        }

    @Test
    fun onlyEvaluationSummariesAreSentNeverContexts() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            f.record("A")
            f.reporter.tick()
            val body = f.onlyBody()
            assertEquals(setOf("instanceHash", "clientName", "clientVersion", "events"), body.keyNames())
            val events = body.getJSONArray("events")
            assertEquals(1, events.length())
            // No example contexts or context shapes: api-delivery derives them from collectContextMode.
            assertEquals(setOf("summaries"), events.getJSONObject(0).keyNames())
        }

    @Test
    fun emptyWindowSendsNothing() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            f.reporter.tick()
            advance(120_000)
            f.reporter.tick()
            assertEquals(0, f.stub.postCount)
            assertEquals(0, f.filesOnDisk())
        }

    // selectedValue shapes (D18 A) and reasons

    @Test
    fun selectedValueShapes() {
        fun shape(
            type: String,
            value: JsonValue,
        ): String {
            val wire = WireValue(type, value)
            val coerced = (typedValueOrNull(wire))
            return TelemetryJson.write(TelemetryReporter.selectedValue(wire, coerced))
        }
        assertEquals("""{"bool":true}""", shape("bool", JsonValue.Bool(true)))
        assertEquals("""{"int":5}""", shape("int", JsonValue.IntV(5)))
        assertEquals("""{"double":1.5}""", shape("double", JsonValue.Dbl(1.5)))
        assertEquals("""{"string":"x"}""", shape("string", JsonValue.Str("x")))
        assertEquals("""{"duration":"PT1S"}""", shape("duration", JsonValue.Str("PT1S")))
        assertEquals("""{"log_level":"INFO"}""", shape("log_level", JsonValue.Str("INFO")))
        assertEquals(
            """{"string_list":{"values":["a","b"]}}""",
            shape("string_list", JsonValue.Arr(listOf(JsonValue.Str("a"), JsonValue.Str("b")))),
        )
        assertEquals(
            """{"json":{"a":[1,2.5,null]}}""",
            shape("json", JsonValue.Obj(mapOf("a" to JsonValue.Arr(listOf(JsonValue.IntV(1), JsonValue.Dbl(2.5), JsonValue.Null))))),
        )
        // A value that does not fit its own type is sent without it.
        assertEquals("{}", shape("int", JsonValue.Str("twelve")))
    }

    private fun typedValueOrNull(wire: WireValue): QuonfigValue? {
        val type = QuonfigValueType.entries.firstOrNull { it.wireName == wire.type } ?: QuonfigValueType.STRING
        return (typedValue(wire, type) as? TypedRead.Ok)?.value
    }

    @Test
    fun reasonIsTheCanonicalIntCode() {
        assertEquals(1, TelemetryReporter.reasonCode(EvaluationReason.STATIC))
        assertEquals(2, TelemetryReporter.reasonCode(EvaluationReason.TARGETING_MATCH))
        assertEquals(3, TelemetryReporter.reasonCode(EvaluationReason.SPLIT))
        assertEquals(4, TelemetryReporter.reasonCode(EvaluationReason.DEFAULT))
        assertEquals(5, TelemetryReporter.reasonCode(EvaluationReason.ERROR))
    }

    @Test
    fun splitCounterCarriesRuleAndWeightedIndex() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            val store =
                storeWith(
                    mapOf(
                        "exp" to
                            eval(
                                "string",
                                JsonValue.Str("b"),
                                reason = EvaluationReason.SPLIT,
                                ruleIndex = 1,
                                weightedValueIndex = 2,
                                configType = "feature_flag",
                            ),
                        "bad" to eval("int", JsonValue.Str("twelve")),
                    ),
                )
            store.exposureRecorder = f.reporter::record
            store.string("exp", "a")
            store.int("bad", 0)
            f.reporter.tick()
            val summaries = f.onlyBody().summaries()
            val exp = summaries.getJSONObject(0).getJSONArray("counters").getJSONObject(0)
            assertEquals(3, exp.getInt("reason"))
            assertEquals(1, exp.getInt("ruleIndex"))
            assertEquals(2, exp.getInt("weightedValueIndex"))
            val bad = summaries.getJSONObject(1).getJSONArray("counters").getJSONObject(0)
            assertEquals(5, bad.getInt("reason"))
            assertEquals(0, bad.getJSONObject("selectedValue").length())
        }

    // What counts (D19 A, qfg-koqy)

    @Test
    fun onlyExposedReadsOfPresentKeysCount() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            f.store.isEnabled("A-0")
            f.store.isEnabled("A-0", logExposure = false)
            f.store.details("A-0")
            f.store.string("missing-key", "d")
            f.store.isEnabled("missing-flag")
            f.reporter.tick()
            val summaries = f.onlyBody().summaries()
            assertEquals(1, summaries.length())
            assertEquals("A-0", summaries.getJSONObject(0).getString("key"))
            assertEquals(
                1,
                summaries
                    .getJSONObject(0)
                    .getJSONArray("counters")
                    .getJSONObject(0)
                    .getInt("count"),
            )
            assertFalse(f.stub.body(0).contains("missing"))
        }

    @Test
    fun countersAreKeyedPerEvaluatedValue() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            val store = Store(CapturingLogSink())
            store.exposureRecorder = f.reporter::record
            store.apply(envelope(mapOf("color" to eval("string", JsonValue.Str("red"))), generation = 1))
            store.string("color", "x")
            store.string("color", "x")
            store.apply(
                envelope(
                    mapOf("color" to eval("string", JsonValue.Str("blue"), reason = EvaluationReason.TARGETING_MATCH, ruleIndex = 0)),
                    generation = 2,
                ),
            )
            store.string("color", "x")
            f.reporter.tick()
            val summaries = f.onlyBody().summaries()
            assertEquals(1, summaries.length())
            val counters = summaries.getJSONObject(0).getJSONArray("counters")
            assertEquals(2, counters.length())
            assertEquals("red", counters.getJSONObject(0).getJSONObject("selectedValue").getString("string"))
            assertEquals(2, counters.getJSONObject(0).getInt("count"))
            assertEquals("blue", counters.getJSONObject(1).getJSONObject("selectedValue").getString("string"))
            assertEquals(1, counters.getJSONObject(1).getInt("count"))
        }

    @Test
    fun windowStartAndEndAreEpochMillis() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            advance(1_000)
            f.reporter.tick() // empty: moves the window start
            advance(2_000)
            f.record("A")
            advance(5_000)
            f.reporter.tick()
            val w =
                f
                    .onlyBody()
                    .getJSONArray("events")
                    .getJSONObject(0)
                    .getJSONObject("summaries")
            assertEquals(1_000L, w.getLong("start"))
            assertEquals(8_000L, w.getLong("end"))
        }

    // The client wiring

    private fun flagsBody(vararg keys: String): String =
        keys.joinToString(
            ",",
            prefix = """{"evaluations":{""",
            postfix = """},"meta":{"version":"v1","environment":"production","generation":1}}""",
        ) {
            """"$it":{"value":{"type":"bool","value":true},"configId":"cfg-$it","configType":"feature_flag","valueType":"bool","reason":"STATIC"}"""
        }

    private fun flagsClient(vararg keys: String): HttpClient {
        val body = flagsBody(*keys)
        return object : HttpClient {
            override suspend fun execute(request: HttpRequest): HttpResponse = HttpResponse(200, emptyMap(), body.toByteArray())
        }
    }

    @Test
    fun clientReadsAreRecordedAndFlushPostsThem() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            val q = makeTestClient(flagsClient("checkout", "banner"), user("u1"), telemetry = f.reporter)
            assertTrue(q.isEnabled("checkout"))
            q.isEnabled("banner", logExposure = false)
            q.flush()
            val summaries = f.onlyBody().summaries()
            assertEquals(1, summaries.length())
            assertEquals("checkout", summaries.getJSONObject(0).getString("key"))
            assertEquals("feature_flag", summaries.getJSONObject(0).getString("type"))
            q.shutdown()
        }

    @Test
    fun clientStartsTheFlushLoop() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            val q = makeTestClient(flagsClient("checkout"), user("u1"), telemetry = f.reporter)
            q.isEnabled("checkout")
            advance(60_000)
            assertEquals(1, f.stub.postCount)
            q.shutdown()
        }

    @Test
    fun flushAsyncReportsCompletion() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            val q = makeTestClient(flagsClient("checkout"), user("u1"), telemetry = f.reporter)
            q.isEnabled("checkout")
            val done = AtomicReference<Any?>("pending")
            q.flushAsync { done.set(it) }
            testScheduler.runCurrent()
            assertNull(done.get())
            assertEquals(1, f.stub.postCount)
            q.shutdown()
        }

    @Test
    fun flushWithoutTelemetryIsANoOp() =
        runTest {
            val q = makeTestClient(flagsClient("checkout"), user("u1"))
            q.isEnabled("checkout")
            q.flush()
            q.shutdown()
        }

    // T8 - Shutdown (P8), through the client

    @Test
    fun t8ShutdownSendsTheLiveWindowOnceAndNeverDrainsTheQueue() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            f.stub.script(TelemetryStub.Step.Status(503), TelemetryStub.Step.Status(503))
            val q = makeTestClient(flagsClient("A-0", "B-0", "C-0"), user("u1"), telemetry = f.reporter)
            q.isEnabled("A-0")
            advance(60_000)
            q.isEnabled("B-0")
            advance(60_000)
            assertEquals(2, f.retainedCount)
            assertEquals(2, f.stub.postCount)
            val retainedShas = setOf(f.stub.sha(0))
            // Past the 30s floor, so the final flush may send (it honors the floor and Retry-After, as Swift does).
            advance(31_000)
            q.isEnabled("C-0")
            f.stub.always(TelemetryStub.Step.Hang)

            val start = testScheduler.currentTime
            val closing = launch { q.shutdown() }
            advance(5_000)
            assertTrue("shutdown returned within 5s", closing.isCompleted)
            assertTrue(testScheduler.currentTime - start <= 5_000)
            assertEquals(3, f.stub.postCount)
            val last = f.stub.body(2)
            assertTrue(last.contains("\"C-0\""))
            assertFalse(last.contains("\"A-0\"") || last.contains("\"B-0\""))
            assertFalse(f.stub.sha(2) in retainedShas)
            // The live window was written to disk before its POST, so it is sent on the next start.
            assertEquals(3, f.filesOnDisk())

            advance(10 * 60_000)
            assertEquals(3, f.stub.postCount)
            assertFalse(f.reporter.isRunning)
            q.shutdown()
            q.flush()
            assertEquals(3, f.stub.postCount)
        }

    // Construction from options

    @Test
    fun createFromOptions() {
        val dir = tmp.newFolder()
        val defaults = TelemetryReporter.create(QuonfigOptions.Builder("qf_pk_x").build(), dir, CapturingLogSink())!!
        assertEquals("https://telemetry.quonfig.com/api/v1/telemetry/", defaults.postUrl)
        assertEquals(TelemetryPolicy(), defaults.policy)

        val staging = TelemetryReporter.create(QuonfigOptions.Builder("qf_pk_x").domain("quonfig-staging.com").build(), dir, null)!!
        assertEquals("https://telemetry.quonfig-staging.com/api/v1/telemetry/", staging.postUrl)

        val explicit =
            TelemetryReporter.create(
                QuonfigOptions
                    .Builder("qf_pk_x")
                    .telemetryUrl("http://localhost:6555/")
                    .telemetryFlushInterval(30.seconds)
                    .telemetryTimeoutMillis(9_000)
                    .telemetryMaxRetainedBatches(3)
                    .telemetryMaxRetainedBytes(1_000)
                    .telemetryMaxRetainedAgeMillis(120_000)
                    .telemetryMaxEvaluationSummaries(50)
                    .build(),
                dir,
                null,
            )!!
        assertEquals("http://localhost:6555/api/v1/telemetry/", explicit.postUrl)
        assertEquals(TelemetryPolicy(30.seconds, 9.seconds, 3, 1_000, 120_000.milliseconds, 50), explicit.policy)
        assertEquals(9.seconds, (explicit.httpClientForTesting as UrlConnectionHttpClient).callTimeout)

        assertNull(TelemetryReporter.create(QuonfigOptions.Builder("qf_pk_x").collectEvaluationSummaries(false).build(), dir, null))
    }

    @Test
    fun queueDirectoryIsPerKeyAndEndpoint() {
        val dir = tmp.newFolder()
        val a = TelemetryReporter.queueDirectory(dir, QuonfigOptions.Builder("qf_pk_a").build())
        val b = TelemetryReporter.queueDirectory(dir, QuonfigOptions.Builder("qf_pk_b").build())
        val c = TelemetryReporter.queueDirectory(dir, QuonfigOptions.Builder("qf_pk_a").domain("quonfig-staging.com").build())
        assertEquals(File(dir, "com.quonfig.android/telemetry"), a.parentFile)
        assertNotEquals(a, b)
        assertNotEquals(a, c)
        assertFalse(a.path.contains("qf_pk_a"))
    }

    @Test
    fun optionDefaults() {
        val o = QuonfigOptions.Builder("qf_pk_x").build()
        assertNull(o.telemetryUrl)
        assertTrue(o.collectEvaluationSummaries)
        assertEquals(60.seconds, o.telemetryFlushInterval)
        assertEquals(15.seconds, o.telemetryTimeout)
        assertEquals(5, o.telemetryMaxRetainedBatches)
        assertEquals(524_288, o.telemetryMaxRetainedBytes)
        assertEquals(300.seconds, o.telemetryMaxRetainedAge)
        assertEquals(10_000, o.telemetryMaxEvaluationSummaries)
        assertEquals(60_000L, o.telemetryFlushIntervalMillis)
        assertEquals(15_000L, o.telemetryTimeoutMillis)
        assertEquals(300_000L, o.telemetryMaxRetainedAgeMillis)
    }

    @Test(expected = IllegalArgumentException::class)
    fun nonPositiveTelemetryOptionsAreRejected() {
        QuonfigOptions.Builder("qf_pk_x").telemetryMaxRetainedBatches(0)
    }

    // The real transport

    @Test
    fun urlConnectionClientPostsTheBodyBytes() =
        kotlinx.coroutines.runBlocking {
            val server = MockWebServer().apply { start() }
            try {
                server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "42"))
                val client = UrlConnectionHttpClient(connectTimeout = 5.seconds, readTimeout = 5.seconds, callTimeout = 5.seconds)
                val body = """{"x":"ü"}""".toByteArray()
                val response =
                    client.execute(
                        HttpRequest(
                            server.url("/api/v1/telemetry/").toString(),
                            mapOf("Content-Type" to "application/json"),
                            method = "POST",
                            body = body,
                        ),
                    )
                assertEquals(503, response.status)
                assertEquals("42", response.header("retry-after"))
                val recorded = server.takeRequest()
                assertEquals("POST", recorded.method)
                assertEquals("/api/v1/telemetry/", recorded.path)
                assertEquals(body.toList(), recorded.body.readByteArray().toList())
                assertEquals("application/json", recorded.getHeader("Content-Type"))
            } finally {
                server.shutdown()
            }
        }
}
