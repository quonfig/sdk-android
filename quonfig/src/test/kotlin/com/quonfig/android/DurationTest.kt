package com.quonfig.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.yaml.snakeyaml.Yaml
import java.io.File

/**
 * Duration getter against the shared ISO-8601 grammar fixture
 * (`integration-test-data/tests/duration/grammar.yaml`), vendored as
 * `fixtures/duration-grammar.yaml` with a drift guard (sdk-swift `DurationTests`).
 */
class DurationTest {
    private val vendored = Fixtures.text("duration-grammar.yaml")

    @Suppress("UNCHECKED_CAST")
    private val grammar = Yaml().load<Map<String, Any?>>(vendored)

    @Suppress("UNCHECKED_CAST")
    private val valid: List<Pair<String, Long>> =
        (grammar["valid"] as List<Map<String, Any?>>).map { it["value"] as String to (it["millis"] as Number).toLong() }

    @Suppress("UNCHECKED_CAST")
    private val invalid: List<String> = grammar["invalid"] as List<String>

    @Test
    fun vendoredFixtureMatchesIntegrationTestData() {
        val itd = Fixtures.itdDir()
        assumeTrue("no integration-test-data checkout", itd != null)
        val upstream = File(itd, "tests/duration/grammar.yaml").readText()
        assertEquals("fixtures/duration-grammar.yaml drifted from integration-test-data; copy it over", upstream, vendored)
    }

    @Test
    fun fixtureIsNotEmpty() {
        assertTrue(valid.size > 10)
        assertTrue(invalid.size > 10)
    }

    @Test
    fun parserMatchesTheGrammar() {
        for ((value, millis) in valid) assertEquals("parse($value)", millis, parseIsoDurationMillis(value))
        for (value in invalid) assertNull("parse(${value.encodeForMessage()})", parseIsoDurationMillis(value))
    }

    @Test
    fun validDurationsReadThroughTheGetter() {
        val s =
            storeWith(
                valid
                    .mapIndexed {
                        i,
                        (v, _),
                        ->
                        "d$i" to eval("duration", JsonValue.Str(v), reason = EvaluationReason.STATIC)
                    }.toMap(),
            )
        valid.forEachIndexed { i, (v, millis) ->
            assertEquals("duration($v)", millis, s.durationMillis("d$i", -1))
            val d = s.details("d$i")
            assertEquals(EvaluationReason.STATIC, d.reason)
            assertEquals(QuonfigValue.Str(v), d.value)
        }
    }

    @Test
    fun invalidDurationsReturnDefaultAndErrorDetails() {
        val s = storeWith(invalid.mapIndexed { i, v -> "d$i" to eval("duration", JsonValue.Str(v)) }.toMap())
        invalid.forEachIndexed { i, v ->
            assertEquals("duration(${v.encodeForMessage()})", 7500L, s.durationMillis("d$i", 7500))
            val d = s.details("d$i")
            assertEquals(EvaluationReason.ERROR, d.reason)
            assertNull("the malformed string is never surfaced", d.value)
        }
    }

    @Test
    fun defaultsForAbsentWrongTypeAndNonStringWire() {
        val s =
            storeWith(
                mapOf(
                    "str" to eval("string", JsonValue.Str("PT5S")),
                    "num" to eval("duration", JsonValue.IntV(5000)),
                    "obj" to eval("duration", JsonValue.Obj(mapOf("definition" to JsonValue.Str("PT5S")))),
                    "d" to eval("duration", JsonValue.Str("PT1.5S")),
                ),
            )
        for (k in listOf("missing", "str", "num", "obj")) assertEquals(k, 3L, s.durationMillis(k, 3))
        assertEquals(1500L, s.durationMillis("d", 0, logExposure = false))
    }

    private fun String.encodeForMessage(): String =
        buildString {
            this@encodeForMessage.forEach {
                if (it.code < 0x20 ||
                    it.code > 0x7e
                ) {
                    append("\\u%04x".format(it.code))
                } else {
                    append(it)
                }
            }
        }
}
