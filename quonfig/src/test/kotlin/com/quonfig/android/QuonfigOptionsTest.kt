package com.quonfig.android

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** The options builder (plan section 6, K6) and how its transport options reach the loader. */
class QuonfigOptionsTest {
    @Test
    fun defaultsMatchSwift() {
        val o = QuonfigOptions.Builder("qf_pk_x").build()
        assertEquals("quonfig.com", o.domain)
        assertNull(o.apiUrls)
        assertEquals(CollectContextMode.PERIODIC_EXAMPLE, o.collectContextMode)
        assertEquals(10.seconds, o.requestTimeout)
        assertEquals(30.seconds, o.resourceTimeout)
        assertEquals(10_000L, o.requestTimeoutMillis)
        assertEquals(30_000L, o.resourceTimeoutMillis)
        assertTrue(o.customHeaders.headers().isEmpty())
    }

    @Test
    fun millisSettersMatchTheDurationSetters() {
        val a =
            QuonfigOptions
                .Builder("qf_pk_x")
                .requestTimeoutMillis(2_500)
                .resourceTimeoutMillis(7_000)
                .build()
        val b =
            QuonfigOptions
                .Builder("qf_pk_x")
                .requestTimeout(2.5.seconds)
                .resourceTimeout(7.seconds)
                .build()
        assertEquals(a.requestTimeout, b.requestTimeout)
        assertEquals(a.resourceTimeout, b.resourceTimeout)
    }

    @Test(expected = IllegalArgumentException::class)
    fun aNonPositiveRequestTimeoutIsRejected() {
        QuonfigOptions.Builder("qf_pk_x").requestTimeoutMillis(0)
    }

    @Test
    fun theLoaderSendsCustomHeadersPerRequestAndTheContextMode() =
        runTest {
            val calls = AtomicInteger()
            val options =
                QuonfigOptions
                    .Builder("qf_pk_x")
                    .apiUrls(listOf("https://primary.quonfig.com"))
                    .collectContextMode(CollectContextMode.SHAPE_ONLY)
                    .customHeaders { mapOf("X-Proxy-Token" to "t${calls.incrementAndGet()}") }
                    .build()
            val http = ScriptedHttpClient(mapOf("primary" to listOf(ScriptedHttpClient.Step.Respond(200, envelopeBody(1)))))
            val loader = Quonfig.loaderFor(options, user("u"), http)
            loader.load()
            loader.load()
            val sent = http.calls.map { it.request }
            assertEquals(listOf("t1", "t2"), sent.map { it.headers["X-Proxy-Token"] })
            assertTrue(sent.all { it.url.endsWith("?collectContextMode=SHAPE_ONLY") })
        }
}
