package com.quonfig.sample

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

class FixtureServerTest {
    private lateinit var server: FixtureServer

    @Before
    fun setUp() {
        server = FixtureServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.stop()
    }

    /** The path the SDK builds: percent-encode(base64url-no-padding(canonical JSON)). */
    private fun evalPath(contextJson: String): String {
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(contextJson.toByteArray(Charsets.UTF_8))
        return "/api/v2/configs/eval-with-context/$b64?collectContextMode=PERIODIC_EXAMPLE"
    }

    private fun value(
        envelope: JSONObject,
        key: String,
    ): Any =
        envelope
            .getJSONObject("evaluations")
            .getJSONObject(key)
            .getJSONObject("value")
            .get("value")

    @Test
    fun userKeyFromPathDecodesTheSdkContextSegment() {
        assertEquals("bob", FixtureServer.userKeyFromPath(evalPath("""{"user":{"email":"b@x.test","key":"bob"}}""")))
        assertEquals("ünï", FixtureServer.userKeyFromPath(evalPath("""{"user":{"key":"ünï"}}""")))
        assertNull(FixtureServer.userKeyFromPath(evalPath("""{"device":{"key":"d1"}}""")))
        assertNull(FixtureServer.userKeyFromPath("/api/v2/configs/eval-with-context/!!!"))
    }

    @Test
    fun envelopeDependsOnTheUser() {
        val alice = JSONObject(FixtureServer.envelopeFor("alice", tick = 1))
        val bob = JSONObject(FixtureServer.envelopeFor("bob", tick = 1))

        assertEquals(true, value(alice, SampleFlags.NEW_CHECKOUT))
        assertEquals(false, value(bob, SampleFlags.NEW_CHECKOUT))
        assertEquals("green", value(alice, SampleFlags.BUTTON_COLOR))
        assertEquals("purple", value(bob, SampleFlags.BUTTON_COLOR))
        assertEquals("DEBUG", value(alice, SampleFlags.LOG_LEVEL))
        assertEquals("WARN", value(bob, SampleFlags.LOG_LEVEL))
        assertEquals(
            "log_level",
            alice
                .getJSONObject("evaluations")
                .getJSONObject(SampleFlags.LOG_LEVEL)
                .getJSONObject("value")
                .getString("type"),
        )
    }

    @Test
    fun rateLimitMovesWithEachTickSoPollsShowAChange() {
        val first = JSONObject(FixtureServer.envelopeFor("alice", tick = 1))
        val second = JSONObject(FixtureServer.envelopeFor("alice", tick = 2))
        assertNotEquals(value(first, SampleFlags.RATE_LIMIT), value(second, SampleFlags.RATE_LIMIT))
    }

    @Test
    fun servesEvalAndTelemetryOverARealSocket() {
        val base = "http://127.0.0.1:${server.port}"

        val get = URL(base + evalPath("""{"user":{"key":"bob"}}""")).openConnection() as HttpURLConnection
        assertEquals(200, get.responseCode)
        assertNotNull(get.getHeaderField("ETag"))
        val body = JSONObject(get.inputStream.bufferedReader().readText())
        assertEquals("purple", value(body, SampleFlags.BUTTON_COLOR))

        val post = URL("$base/api/v1/telemetry/").openConnection() as HttpURLConnection
        post.requestMethod = "POST"
        post.doOutput = true
        post.setRequestProperty("Content-Type", "application/json")
        post.outputStream.use { it.write("""{"events":[]}""".toByteArray()) }
        assertEquals(200, post.responseCode)
        assertEquals(1, server.telemetryPosts)

        val other = URL("$base/nope").openConnection() as HttpURLConnection
        assertEquals(404, other.responseCode)
    }
}
