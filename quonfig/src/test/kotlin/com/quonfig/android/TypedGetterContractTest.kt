package com.quonfig.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The cross-SDK typed-getter contract (qfg-zvyy), hand-ported from sdk-swift
 * `TypedGetterContractTests.swift`. Values are installed in memory so the
 * matrix sees the exact stored types (JSON would fold 3.0 into 3).
 * [ItdGetterContractTest] runs the ITD matrix itself through the decoder.
 *
 * A read that cannot return a value of the getter's type returns the
 * caller's default and logs one WARN per key. No string coercion; int <->
 * double converts only when exact; `isEnabled` is true only for a stored
 * bool true.
 */
class TypedGetterContractTest {
    private fun e(
        type: String,
        value: JsonValue,
    ) = eval(type, value, reason = EvaluationReason.STATIC, configId = "cfg_$type")

    private val matrix: Map<String, Evaluation> =
        mapOf(
            "c.bool" to e("bool", JsonValue.Bool(true)),
            "c.bool.false" to e("bool", JsonValue.Bool(false)),
            "c.int" to e("int", JsonValue.IntV(42)),
            "c.double" to e("double", JsonValue.Dbl(3.5)),
            "c.double.whole" to e("double", JsonValue.Dbl(3.0)),
            // api-delivery (Go encoding/json) writes a whole float64 as `3`, which decodes to IntV.
            "c.double.wire_int" to e("double", JsonValue.IntV(3)),
            "c.double.maxsafe" to e("double", JsonValue.Dbl(9_007_199_254_740_991.0)),
            "c.double.unsafe" to e("double", JsonValue.Dbl(9_007_199_254_740_992.0)),
            "c.double.huge" to e("double", JsonValue.Dbl(1e300)),
            "c.string" to e("string", JsonValue.Str("fast")),
            "c.string.false" to e("string", JsonValue.Str("false")),
            "c.string.true" to e("string", JsonValue.Str("true")),
            "c.string.number" to e("string", JsonValue.Str("3")),
            "c.string.duration" to e("string", JsonValue.Str("PT1S")),
            "c.log_level" to e("log_level", JsonValue.Str("WARN")),
            "c.string_list" to e("string_list", JsonValue.Arr(listOf(JsonValue.Str("a"), JsonValue.Str("b")))),
            "c.duration" to e("duration", JsonValue.Str("PT30S")),
            "c.json" to e("json", JsonValue.Obj(mapOf("a" to JsonValue.IntV(1)))),
            "c.int.malformed" to e("int", JsonValue.Str("twelve")),
            "c.double.malformed" to e("double", JsonValue.Str("abc")),
            "c.provided" to e("provided", JsonValue.Obj(mapOf("source" to JsonValue.Str("ENV_VAR"), "lookup" to JsonValue.Str("UNSET")))),
        )

    private val keys = matrix.keys.sorted()

    private fun store(logs: CapturingLogSink = CapturingLogSink()) = storeWith(matrix, logs)

    @Test
    fun isEnabledIsTrueOnlyForStoredBoolTrue() {
        val s = store()
        for (k in keys) assertEquals("isEnabled($k)", k == "c.bool", s.isEnabled(k))
    }

    @Test
    fun stringGetterReadsOnlyStringAndLogLevel() {
        val s = store()
        val want =
            mapOf(
                "c.string" to "fast",
                "c.string.false" to "false",
                "c.string.true" to "true",
                "c.string.number" to "3",
                "c.string.duration" to "PT1S",
                "c.log_level" to "WARN",
            )
        for (k in keys) assertEquals("string($k)", want[k] ?: "DEFAULT", s.string(k, "DEFAULT"))
    }

    @Test
    fun intGetterSafeConversionsOnly() {
        val s = store()
        val want = mapOf("c.int" to 42L, "c.double.whole" to 3L, "c.double.wire_int" to 3L, "c.double.maxsafe" to 9_007_199_254_740_991L)
        for (k in keys) assertEquals("int($k)", want[k] ?: -1L, s.int(k, -1))
    }

    @Test
    fun doubleGetterReadsDoubleAndInt() {
        val s = store()
        val want =
            mapOf(
                "c.int" to 42.0,
                "c.double" to 3.5,
                "c.double.whole" to 3.0,
                "c.double.wire_int" to 3.0,
                "c.double.maxsafe" to 9_007_199_254_740_991.0,
                "c.double.unsafe" to 9_007_199_254_740_992.0,
                "c.double.huge" to 1e300,
            )
        for (k in keys) assertEquals("double($k)", want[k] ?: -1.0, s.double(k, -1.0), 0.0)
    }

    @Test
    fun stringListGetterReadsOnlyStringList() {
        val s = store()
        for (k in keys) {
            assertEquals(
                "stringList($k)",
                if (k ==
                    "c.string_list"
                ) {
                    listOf("a", "b")
                } else {
                    listOf("DEFAULT")
                },
                s.stringList(k, listOf("DEFAULT")),
            )
        }
    }

    @Test
    fun durationGetterReadsOnlyDuration() {
        val s = store()
        for (k in keys) assertEquals("duration($k)", if (k == "c.duration") 30_000L else -1L, s.durationMillis(k, -1))
    }

    @Test
    fun jsonGetterReadsOnlyJson() {
        val s = store()
        for (k in keys) {
            if (k == "c.json") assertEquals(mapOf("a" to 1L), s.json(k)) else assertNull("json($k)", s.json(k))
        }
    }

    @Test
    fun intGetterNeverTrapsOrTruncates() {
        val s =
            storeWith(
                mapOf(
                    "nan" to e("double", JsonValue.Dbl(Double.NaN)),
                    "inf" to e("double", JsonValue.Dbl(Double.POSITIVE_INFINITY)),
                    "ninf" to e("double", JsonValue.Dbl(Double.NEGATIVE_INFINITY)),
                    "frac" to e("double", JsonValue.Dbl(3.9)),
                    "negfrac" to e("double", JsonValue.Dbl(-3.9)),
                    "minsafe" to e("double", JsonValue.Dbl(-9_007_199_254_740_991.0)),
                    "belowsafe" to e("double", JsonValue.Dbl(-9_007_199_254_740_992.0)),
                    "intfrac" to e("int", JsonValue.Dbl(3.9)),
                    "intwhole" to e("int", JsonValue.Dbl(42.0)),
                    "intunsafe" to e("int", JsonValue.Dbl(1e20)),
                    "int64max" to e("int", JsonValue.IntV(Long.MAX_VALUE)),
                ),
            )
        for (k in listOf("nan", "inf", "ninf", "frac", "negfrac", "belowsafe", "intfrac", "intunsafe")) {
            assertEquals("int($k)", 7L, s.int(k, 7))
        }
        assertEquals(-9_007_199_254_740_991L, s.int("minsafe", 7))
        assertEquals(42L, s.int("intwhole", 7))
        assertEquals(Long.MAX_VALUE, s.int("int64max", 7))
        assertTrue(s.double("nan", 0.0).isNaN())
        assertEquals(7.0, s.double("intfrac", 7.0), 0.0)
    }

    @Test
    fun everyFailedReadLogsOneWarnPerKeyAndNeverTheValue() {
        val logs = CapturingLogSink()
        val s = store(logs)
        repeat(3) {
            for (k in keys) {
                s.isEnabled(k)
                s.string(k, "d")
                s.int(k, 0)
                s.double(k, 0.0)
                s.stringList(k, emptyList())
                s.durationMillis(k, 0)
                s.json(k)
                s.isEnabled(k, logExposure = false)
                s.int(k, 0, logExposure = false)
            }
        }
        for (k in keys) assertEquals("WARNs for $k:\n${logs.all()}", 1, logs.count(QuonfigLogLevel.WARN, "\"$k\""))
        for (secret in listOf("fast", "twelve", "abc", "ENV_VAR", "UNSET")) {
            assertFalse("log leaked a value: $secret", logs.lines.any { it.second.contains(secret) })
        }
        assertTrue(
            logs.lines
                .first()
                .second
                .startsWith("[quonfig] read of \""),
        )
    }

    @Test
    fun successfulReadsDoNotLog() {
        val logs = CapturingLogSink()
        val s = store(logs)
        s.isEnabled("c.bool")
        s.isEnabled("c.bool.false")
        s.string("c.string", "d")
        s.int("c.int", 0)
        s.double("c.int", 0.0)
        s.int("c.double.whole", 0)
        s.stringList("c.string_list", emptyList())
        s.durationMillis("c.duration", 0)
        s.json("c.json")
        assertEquals(logs.all(), 0, logs.lines.size)
    }

    @Test
    fun missingKeyTypedReadIsNotLoggedButIsEnabledLogsOnce() {
        val logs = CapturingLogSink()
        val s = store(logs)
        assertEquals("d", s.string("missing.key", "d"))
        assertEquals(5L, s.int("missing.key", 5))
        assertNull(s.json("missing.key"))
        assertEquals(0, logs.count(QuonfigLogLevel.WARN, "missing.key"))
        repeat(3) { assertFalse(s.isEnabled("missing.flag")) }
        assertEquals(1, logs.count(QuonfigLogLevel.WARN, "missing.flag"))
    }

    @Test
    fun readsBeforeReadyDoNotLog() {
        val logs = CapturingLogSink()
        val s = Store(logs)
        assertFalse(s.isEnabled("any.flag"))
        assertEquals(4L, s.int("any.int", 4))
        assertEquals(0, logs.lines.size)
    }

    @Test
    fun typedDetailsReportTypeMismatch() {
        val logs = CapturingLogSink()
        val s = store(logs)
        val mismatch = s.details("c.string.false", QuonfigValueType.BOOL)
        assertNull(mismatch.value)
        assertEquals(EvaluationReason.ERROR, mismatch.reason)
        assertEquals(EvaluationErrorCode.TYPE_MISMATCH, mismatch.errorCode)
        assertEquals("default", mismatch.variant)
        assertEquals("cfg_string", mismatch.configId)

        assertEquals(EvaluationErrorCode.TYPE_MISMATCH, s.details("c.double", QuonfigValueType.INT).errorCode)
        assertEquals(EvaluationErrorCode.TYPE_MISMATCH, s.details("c.int.malformed", QuonfigValueType.INT).errorCode)

        val widened = s.details("c.int", QuonfigValueType.DOUBLE)
        assertEquals(QuonfigValue.Dbl(42.0), widened.value)
        assertEquals(EvaluationReason.STATIC, widened.reason)
        assertNull(widened.errorCode)
        assertEquals(QuonfigValue.IntV(3), s.details("c.double.whole", QuonfigValueType.INT).value)
        assertEquals(QuonfigValue.Str("PT30S"), s.details("c.duration", QuonfigValueType.DURATION).value)
        assertEquals(QuonfigValue.Str("WARN"), s.details("c.log_level", QuonfigValueType.STRING).value)
        assertEquals(EvaluationErrorCode.FLAG_NOT_FOUND, s.details("missing.key", QuonfigValueType.STRING).errorCode)

        assertEquals(1, logs.count(QuonfigLogLevel.WARN, "c.string.false"))
        assertEquals(0, logs.count(QuonfigLogLevel.WARN, "missing.key"))
    }

    @Test
    fun untypedDetailsOnMalformedValueIsErrorWithoutTheValue() {
        val s = store()
        for (k in listOf("c.int.malformed", "c.double.malformed")) {
            val d = s.details(k)
            assertNull(k, d.value)
            assertEquals(k, EvaluationReason.ERROR, d.reason)
            assertEquals(k, EvaluationErrorCode.TYPE_MISMATCH, d.errorCode)
        }
        assertEquals(QuonfigValue.IntV(42), s.details("c.int").value)
        assertNull(s.details("c.int").errorCode)
    }
}
