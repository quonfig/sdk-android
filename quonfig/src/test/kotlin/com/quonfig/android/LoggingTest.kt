package com.quonfig.android

import com.quonfig.android.ScriptedHttpClient.Step
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * The log-level gate (plan section 6, Logging gate). Port of sdk-swift
 * `LoggingTests.swift`: the TRACE..FATAL ladder, `shouldLog` (the frontend
 * analog of sdk-go `Client.ShouldLog`) and `QuonfigLogger`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LoggingTest {
    private val loggerKey = "log-level.test"

    private fun body(level: String?): String {
        val entry =
            if (level == null) {
                ""
            } else {
                """"$loggerKey":{"value":{"type":"log_level","value":"$level"},"configId":"c1",""" +
                    """"configType":"log_level","valueType":"log_level","reason":"STATIC"}"""
            }
        return """{"evaluations":{$entry},"meta":{"version":"1","environment":"production"}}"""
    }

    private suspend fun TestScope.client(level: String?): Quonfig =
        makeTestClient(HandlerHttpClient { _, _ -> Step.Respond(200, body(level)) }, user("u"))

    private class CaptureSink : QuonfigLogSink {
        val emitted = mutableListOf<QuonfigLogLevel>()
        val messages = mutableListOf<String>()

        override fun emit(
            level: QuonfigLogLevel,
            message: String,
        ) {
            emitted.add(level)
            messages.add(message)
        }
    }

    @Test
    fun levelOrderingMatchesTheGoLadder() {
        assertEquals(
            listOf("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL"),
            QuonfigLogLevel.entries.map { it.wireName },
        )
        assertTrue(QuonfigLogLevel.TRACE < QuonfigLogLevel.DEBUG)
        assertTrue(QuonfigLogLevel.ERROR < QuonfigLogLevel.FATAL)
    }

    @Test
    fun wireParsingIsCaseInsensitiveAndLenient() {
        assertEquals(QuonfigLogLevel.WARN, QuonfigLogLevel.fromWire("WARN"))
        assertEquals(QuonfigLogLevel.WARN, QuonfigLogLevel.fromWire("warn"))
        assertEquals(QuonfigLogLevel.INFO, QuonfigLogLevel.fromWire("  Info "))
        assertEquals(QuonfigLogLevel.WARN, QuonfigLogLevel.fromWire("WARNING"))
        assertEquals(QuonfigLogLevel.FATAL, QuonfigLogLevel.fromWire("CRITICAL"))
        assertNull(QuonfigLogLevel.fromWire("loud"))
        assertNull(QuonfigLogLevel.fromWire(""))
    }

    @Test
    fun shouldLogGatesAtTheConfiguredThreshold() =
        runTest {
            val q = client("WARN")
            assertFalse(q.shouldLog(QuonfigLogLevel.TRACE, loggerKey))
            assertFalse(q.shouldLog(QuonfigLogLevel.DEBUG, loggerKey))
            assertFalse(q.shouldLog(QuonfigLogLevel.INFO, loggerKey))
            assertTrue(q.shouldLog(QuonfigLogLevel.WARN, loggerKey))
            assertTrue(q.shouldLog(QuonfigLogLevel.ERROR, loggerKey))
            assertTrue(q.shouldLog(QuonfigLogLevel.FATAL, loggerKey))
            assertEquals(QuonfigLogLevel.WARN, q.logLevelThreshold(loggerKey))
            q.shutdown()
        }

    @Test
    fun shouldLogIsPermissiveWhenTheConfigIsAbsent() =
        runTest {
            val q = client(null)
            assertNull(q.logLevelThreshold(loggerKey))
            QuonfigLogLevel.entries.forEach { assertTrue("absent config permits $it", q.shouldLog(it, loggerKey)) }
            q.shutdown()
        }

    @Test
    fun shouldLogIsPermissiveForAnUnknownLevel() =
        runTest {
            val q = client("loud")
            assertNull(q.logLevelThreshold(loggerKey))
            assertTrue(q.shouldLog(QuonfigLogLevel.TRACE, loggerKey))
            q.shutdown()
        }

    @Test
    fun loggerEmitsTheContiguousTailAboveTheThreshold() =
        runTest {
            val q = client("WARN")
            val sink = CaptureSink()
            val log = QuonfigLogger(q, loggerKey, sink)
            log.trace("t")
            log.debug("d")
            log.info("i")
            log.warn("w")
            log.error("e")
            log.fatal("f")
            assertEquals(listOf(QuonfigLogLevel.WARN, QuonfigLogLevel.ERROR, QuonfigLogLevel.FATAL), sink.emitted)
            assertEquals(listOf("w", "e", "f"), sink.messages)
            q.shutdown()
        }

    @Test
    fun loggerDoesNotBuildSuppressedMessages() =
        runTest {
            val q = client("ERROR")
            val sink = CaptureSink()
            val log = QuonfigLogger(q, loggerKey, sink)
            val built = AtomicInteger()
            log.debug { "debug ${built.incrementAndGet()}" }
            log.error { "error ${built.incrementAndGet()}" }
            log.log(QuonfigLogLevel.INFO) { "info ${built.incrementAndGet()}" }
            assertEquals(listOf(QuonfigLogLevel.ERROR), sink.emitted)
            assertEquals("only the surviving record's message is built", 1, built.get())
            q.shutdown()
        }

    @Test
    fun readingTheLevelRecordsNoExposure() =
        runTest {
            val q = client("WARN")
            val exposures = AtomicInteger()
            q.storeForTesting.exposureRecorder = { _, _, _ -> exposures.incrementAndGet() }
            q.shouldLog(QuonfigLogLevel.INFO, loggerKey)
            assertEquals(0, exposures.get())
            q.shutdown()
        }
}
