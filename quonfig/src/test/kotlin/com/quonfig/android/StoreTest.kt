package com.quonfig.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Captures log lines; the store's default sink is `android.util.Log`, which JVM tests cannot call. */
class CapturingLogSink : QuonfigLogSink {
    val lines: MutableList<Pair<QuonfigLogLevel, String>> = java.util.Collections.synchronizedList(mutableListOf())

    override fun emit(
        level: QuonfigLogLevel,
        message: String,
    ) {
        lines.add(level to message)
    }

    fun count(
        level: QuonfigLogLevel,
        substring: String = "",
    ): Int = lines.count { it.first == level && it.second.contains(substring) }

    fun all(): String = lines.joinToString("\n") { "${it.first} ${it.second}" }
}

internal fun eval(
    type: String,
    value: JsonValue?,
    reason: EvaluationReason? = null,
    ruleIndex: Int? = null,
    weightedValueIndex: Int? = null,
    configId: String = "cfg",
    configType: String = "config",
): Evaluation = Evaluation(WireValue(type, value), configId, configType, type, reason, ruleIndex, weightedValueIndex)

internal fun envelope(
    evaluations: Map<String, Evaluation>,
    generation: Long = 0,
): EvalEnvelope = EvalEnvelope(evaluations, EvalMeta(version = "1", environment = "production", generation = generation))

internal fun storeWith(
    evaluations: Map<String, Evaluation>,
    logs: CapturingLogSink = CapturingLogSink(),
): Store = Store(logs).also { it.apply(envelope(evaluations)) }

/**
 * Store behaviour: typed getters, reasons and variants, details, diff before
 * notify, subscribers, reads-before-ready, the reject-older generation guard
 * and context isolation. Port of sdk-swift `StoreTests.swift` and the store
 * half of `OrderingGuardTests.swift` (plan TDD step 3).
 */
class StoreTest {
    @Test
    fun typedGettersReturnValues() {
        val store =
            storeWith(
                mapOf(
                    "flag" to eval("bool", JsonValue.Bool(true)),
                    "name" to eval("string", JsonValue.Str("blue")),
                    "limit" to eval("int", JsonValue.IntV(100)),
                    "ratio" to eval("double", JsonValue.Dbl(0.5)),
                    "hosts" to eval("string_list", JsonValue.Arr(listOf(JsonValue.Str("a"), JsonValue.Str("b")))),
                    "ttl" to eval("duration", JsonValue.Str("PT1.5S")),
                ),
            )
        assertTrue(store.isEnabled("flag"))
        assertEquals("blue", store.string("name", "x"))
        assertEquals(100L, store.int("limit", 0))
        assertEquals(0.5, store.double("ratio", 0.0), 0.0)
        assertEquals(listOf("a", "b"), store.stringList("hosts", emptyList()))
        assertEquals(1500L, store.durationMillis("ttl", 0))
        assertEquals(1.5.seconds, store.duration("ttl", 0.seconds))
    }

    @Test
    fun gettersFallBackToDefaultOnAbsentOrWrongType() {
        val store = storeWith(mapOf("name" to eval("string", JsonValue.Str("blue"))))
        assertFalse(store.isEnabled("missing"))
        assertEquals("fallback", store.string("missing", "fallback"))
        assertEquals(42L, store.int("missing", 42))
        assertEquals(1.5, store.double("missing", 1.5), 0.0)
        assertEquals(listOf("d"), store.stringList("missing", listOf("d")))
        assertEquals(7.milliseconds, store.duration("missing", 7.milliseconds))
        assertNull(store.json("missing"))
        assertEquals(7L, store.int("name", 7))
        assertFalse(store.isEnabled("name"))
    }

    @Test
    fun numericConversionsAreExactOnly() {
        val store =
            storeWith(
                mapOf(
                    "wholeDouble" to eval("double", JsonValue.Dbl(3.0)),
                    "intAsDouble" to eval("int", JsonValue.IntV(5)),
                    "huge" to eval("double", JsonValue.Dbl(1e20)),
                    "hugeNegative" to eval("double", JsonValue.Dbl(-1e20)),
                    "twoTo63" to eval("double", JsonValue.Dbl(9.223372036854775808e18)),
                    "bigIntWire" to eval("int", JsonValue.Dbl(1e20)),
                    "wholeInRange" to eval("int", JsonValue.Dbl(42.0)),
                ),
            )
        assertEquals(3L, store.int("wholeDouble", 0))
        assertEquals(5.0, store.double("intAsDouble", 0.0), 0.0)
        assertEquals(7L, store.int("huge", 7))
        assertEquals(7L, store.int("hugeNegative", 7))
        assertEquals(7L, store.int("twoTo63", 7))
        assertEquals(8L, store.int("huge", 8, logExposure = false))
        assertEquals(1e20, store.double("huge", 0.0), 0.0)
        assertEquals(3L, store.int("bigIntWire", 3))
        assertFalse(store.isEnabled("bigIntWire"))
        assertEquals("d", store.string("bigIntWire", "d"))
        assertEquals(42L, store.int("wholeInRange", 0))
    }

    /** D2b A: `json` returns any JSON value (object, array or scalar), as plain Kotlin values. */
    @Test
    fun jsonGetterReturnsPlainValues() {
        val store =
            storeWith(
                mapOf(
                    "pricing" to eval("json", JsonValue.Obj(mapOf("tier" to JsonValue.Str("pro"), "seats" to JsonValue.IntV(10)))),
                    "array" to eval("json", JsonValue.Arr(listOf(JsonValue.IntV(1)))),
                    "scalar" to eval("json", JsonValue.Dbl(2.5)),
                    "stringified" to eval("json", JsonValue.Str("{\"a\":1}")),
                    "nullJson" to eval("json", JsonValue.Null),
                    "str" to eval("string", JsonValue.Str("x")),
                ),
            )
        assertEquals(mapOf("tier" to "pro", "seats" to 10L), store.json("pricing"))
        assertEquals(listOf(1L), store.json("array"))
        assertEquals(2.5, store.json("scalar"))
        assertNull("stringified JSON is malformed", store.json("stringified"))
        assertNull(store.json("nullJson"))
        assertNull(store.json("str"))
    }

    @Test
    fun stringListRequiresEveryItemToBeAString() {
        val store =
            storeWith(
                mapOf(
                    "empty" to eval("string_list", JsonValue.Arr(emptyList())),
                    "mixed" to eval("string_list", JsonValue.Arr(listOf(JsonValue.Str("a"), JsonValue.IntV(1)))),
                    "hosts" to eval("string_list", JsonValue.Arr(listOf(JsonValue.Str("a")))),
                ),
            )
        assertEquals(emptyList<String>(), store.stringList("empty", listOf("x")))
        assertEquals(listOf("x"), store.stringList("mixed", listOf("x")))
        assertEquals(QuonfigValue.StrList(listOf("a")), store.details("hosts").value)
    }

    @Test
    fun detailsReasonsAndVariants() {
        val store =
            storeWith(
                mapOf(
                    "stat" to
                        eval("bool", JsonValue.Bool(true), reason = EvaluationReason.STATIC, configId = "c1", configType = "feature_flag"),
                    "target" to eval("bool", JsonValue.Bool(true), reason = EvaluationReason.TARGETING_MATCH, ruleIndex = 2),
                    "targetNoIndex" to eval("bool", JsonValue.Bool(true), reason = EvaluationReason.TARGETING_MATCH),
                    "split" to eval("bool", JsonValue.Bool(true), reason = EvaluationReason.SPLIT, weightedValueIndex = 1),
                    "absentReason" to eval("bool", JsonValue.Bool(true)),
                    "errorReason" to eval("bool", JsonValue.Bool(true), reason = EvaluationReason.ERROR),
                ),
            )
        assertEquals(
            EvaluationDetails(QuonfigValue.Bool(true), EvaluationReason.STATIC, null, null, "static", "c1", "feature_flag", null),
            store.details("stat"),
        )
        val t = store.details("target")
        assertEquals(EvaluationReason.TARGETING_MATCH, t.reason)
        assertEquals(2, t.ruleIndex)
        assertEquals("targeting:2", t.variant)
        assertEquals("targeting:0", store.details("targetNoIndex").variant)
        val s = store.details("split")
        assertEquals(EvaluationReason.SPLIT, s.reason)
        assertEquals(1, s.weightedValueIndex)
        assertEquals("split:1", s.variant)
        assertEquals(EvaluationReason.STATIC, store.details("absentReason").reason)
        assertEquals("default", store.details("errorReason").variant)
    }

    @Test
    fun detailsForMissingKeyAndBeforeReady() {
        val store = storeWith(mapOf("flag" to eval("bool", JsonValue.Bool(true))))
        val missing = store.details("missing")
        assertEquals(EvaluationReason.ERROR, missing.reason)
        assertEquals("default", missing.variant)
        assertEquals(EvaluationErrorCode.FLAG_NOT_FOUND, missing.errorCode)
        assertNull(missing.value)

        val cold = Store(CapturingLogSink())
        assertFalse(cold.isReady)
        assertEquals(EvaluationErrorCode.PROVIDER_NOT_READY, cold.details("flag").errorCode)
        assertEquals(EvaluationErrorCode.PROVIDER_NOT_READY, cold.details("flag", QuonfigValueType.BOOL).errorCode)
        assertEquals(EvaluationReason.ERROR, cold.details("flag").reason)
    }

    @Test
    fun untypedDetailsOfUnknownTypeAndNullValue() {
        val store =
            storeWith(
                mapOf(
                    "future" to eval("weighted_values", JsonValue.Obj(mapOf("x" to JsonValue.IntV(1)))),
                    "nullValue" to eval("bool", null),
                ),
            )
        assertEquals(QuonfigValue.Json(mapOf("x" to 1L)), store.details("future").value)
        assertEquals(QuonfigValue.Null, store.details("nullValue").value)
        assertFalse(store.isEnabled("nullValue"))
    }

    // Diff before notify

    @Test
    fun unchangedApplyDoesNotNotify() {
        val store = Store(CapturingLogSink())
        val count = AtomicInteger()
        store.subscribe { count.incrementAndGet() }
        val env = envelope(mapOf("flag" to eval("bool", JsonValue.Bool(true))))
        assertTrue(store.apply(env))
        assertEquals(1, count.get())
        assertFalse(store.apply(env))
        assertEquals(1, count.get())
        assertTrue(store.apply(envelope(mapOf("flag" to eval("bool", JsonValue.Bool(false))))))
        assertEquals(2, count.get())
    }

    @Test
    fun diffIsOrderIndependent() {
        val store = Store(CapturingLogSink())
        val count = AtomicInteger()
        store.subscribe { count.incrementAndGet() }
        store.apply(envelope(linkedMapOf("x" to eval("int", JsonValue.IntV(1)), "y" to eval("int", JsonValue.IntV(2)))))
        store.apply(envelope(linkedMapOf("y" to eval("int", JsonValue.IntV(2)), "x" to eval("int", JsonValue.IntV(1)))))
        assertEquals(1, count.get())
    }

    @Test
    fun subscriptionCloseStopsNotificationsAndListenersAreIsolated() {
        val logs = CapturingLogSink()
        val store = Store(logs)
        val a = AtomicInteger()
        val b = AtomicInteger()
        val sub = store.subscribe { a.incrementAndGet() }
        store.subscribe { throw IllegalStateException("bad listener") }
        store.subscribe { b.incrementAndGet() }
        store.apply(envelope(mapOf("a" to eval("int", JsonValue.IntV(1)))))
        assertEquals(1, a.get())
        assertEquals(1, b.get())
        assertEquals(1, logs.count(QuonfigLogLevel.WARN, "callback threw java.lang.IllegalStateException"))
        assertFalse("the exception message is not logged", logs.all().contains("bad listener"))
        sub.close()
        sub.close()
        store.apply(envelope(mapOf("a" to eval("int", JsonValue.IntV(2)))))
        assertEquals(1, a.get())
        assertEquals(2, b.get())
    }

    @Test
    fun immediateReadyCallbacksAndErrorThrowingListenersAreIsolated() {
        val logs = CapturingLogSink()
        val store = Store(logs)
        val after = AtomicInteger()
        store.subscribe { TODO("listener not implemented") }
        store.subscribe { after.incrementAndGet() }
        store.apply(envelope(mapOf("a" to eval("int", JsonValue.IntV(1)))))
        assertEquals("a listener throwing an Error does not stop the rest", 1, after.get())
        assertEquals(1, logs.count(QuonfigLogLevel.WARN, "callback threw kotlin.NotImplementedError"))

        store.onReady { throw IllegalStateException("late ready") }
        assertNull(store.addReadyWaiter { throw IllegalStateException("late waiter") })
        assertEquals(2, logs.count(QuonfigLogLevel.WARN, "callback threw java.lang.IllegalStateException"))
    }

    @Test
    fun readsBeforeReadyAreReplayedOnce() {
        val store = Store(CapturingLogSink())
        val count = AtomicInteger()
        store.onReady { count.incrementAndGet() }
        val removed = AtomicInteger()
        val id = store.addReadyWaiter { removed.incrementAndGet() }!!
        store.removeReadyWaiter(id)
        assertEquals(0, count.get())
        store.apply(envelope(emptyMap()))
        assertTrue("an empty envelope still makes the store ready", store.isReady)
        assertEquals(1, count.get())
        assertEquals(0, removed.get())
        store.apply(envelope(mapOf("a" to eval("int", JsonValue.IntV(2)))))
        assertEquals(1, count.get())
        val late = AtomicInteger()
        store.onReady { late.incrementAndGet() }
        assertNull(store.addReadyWaiter { late.incrementAndGet() })
        assertEquals(2, late.get())
    }

    @Test
    fun exposureRecorderSeesOnlyExposedReadsOfPresentKeys() {
        val store =
            storeWith(
                mapOf(
                    "flag" to eval("bool", JsonValue.Bool(true), reason = EvaluationReason.TARGETING_MATCH, ruleIndex = 1),
                    "bad" to eval("int", JsonValue.Str("twelve")),
                ),
            )
        val seen = mutableListOf<Pair<String, EvaluationDetails>>()
        store.exposureRecorder = { key, details, _ -> seen.add(key to details) }
        assertTrue(store.isEnabled("flag"))
        assertTrue(store.isEnabled("flag", logExposure = false))
        store.int("bad", 0)
        store.string("missing", "d")
        assertEquals(listOf("flag", "bad"), seen.map { it.first })
        assertEquals("targeting:1", seen[0].second.variant)
        assertEquals(EvaluationReason.ERROR, seen[1].second.reason)
    }

    @Test
    fun exposureDecoupledVariantsReturnSameValues() {
        val store =
            storeWith(
                mapOf(
                    "flag" to eval("bool", JsonValue.Bool(true)),
                    "name" to eval("string", JsonValue.Str("blue")),
                    "limit" to eval("int", JsonValue.IntV(9)),
                    "ratio" to eval("double", JsonValue.Dbl(2.5)),
                ),
            )
        assertEquals(store.isEnabled("flag"), store.isEnabled("flag", logExposure = false))
        assertEquals(store.string("name", "x"), store.string("name", "x", logExposure = false))
        assertEquals(store.int("limit", 0), store.int("limit", 0, logExposure = false))
        assertEquals(store.double("ratio", 0.0), store.double("ratio", 0.0, logExposure = false), 0.0)
    }

    // Reject-older generation guard (OrderingGuardTests)

    private fun gen(
        g: Long,
        value: Boolean,
    ) = envelope(mapOf("feature" to eval("bool", JsonValue.Bool(value))), generation = g)

    @Test
    fun freshStoreInstallsAnyGeneration() {
        val store = Store(CapturingLogSink())
        assertTrue(store.apply(gen(1, true)))
        assertTrue(store.isEnabled("feature"))
        assertEquals(1L, store.heldGeneration)
    }

    @Test
    fun rejectOlderDoesNotRegressAnEstablishedClient() {
        val store = Store(CapturingLogSink())
        store.apply(gen(42, true))
        assertFalse(store.apply(gen(41, false)))
        assertTrue(store.isEnabled("feature"))
        assertEquals(42L, store.heldGeneration)
    }

    @Test
    fun sameGenerationSameContentIsNoOpAndDifferentContentInstalls() {
        val store = Store(CapturingLogSink())
        store.apply(gen(42, true))
        assertFalse(store.apply(gen(42, true)))
        assertTrue(store.apply(gen(42, false)))
        assertFalse(store.isEnabled("feature"))
    }

    @Test
    fun healsForwardAndUnversionedCarveOutInstalls() {
        val store = Store(CapturingLogSink())
        store.apply(gen(41, true))
        assertTrue(store.apply(gen(42, false)))
        assertEquals(42L, store.heldGeneration)
        assertTrue("gen <= 0 installs rather than freezing", store.apply(gen(0, true)))
        assertEquals(0L, store.heldGeneration)
        assertTrue(store.isEnabled("feature"))
    }

    @Test
    fun watermarkAdvancesOnIdenticalValuesWithoutNotifying() {
        val store = Store(CapturingLogSink())
        val count = AtomicInteger()
        store.subscribe { count.incrementAndGet() }
        store.apply(gen(41, true))
        assertFalse(store.apply(gen(43, true)))
        assertEquals(43L, store.heldGeneration)
        assertFalse("gen 42 is now older", store.apply(gen(42, false)))
        assertEquals(1, count.get())
    }

    // Context isolation

    @Test
    fun applyIfCurrentDropsAnotherContextsResult() {
        val store = Store(CapturingLogSink())
        store.setContextTag("A")
        assertTrue(store.applyIfCurrent(gen(5, true), "A"))
        assertFalse(store.applyIfCurrent(gen(6, false), "B"))
        assertTrue(store.isEnabled("feature"))
    }

    @Test
    fun contextSwitchBypassesTheGuardAndInstallsCacheOrEmpty() {
        val store = Store(CapturingLogSink())
        store.setContextTag("A")
        store.apply(gen(42, true))
        assertTrue(store.resetForContextSwitch(gen(3, false), "B"))
        assertEquals("an older generation installs on a switch", 3L, store.heldGeneration)
        assertFalse(store.isEnabled("feature"))
        assertTrue(store.resetForContextSwitch(null, "C"))
        assertTrue(store.isReady)
        assertEquals(EvaluationErrorCode.FLAG_NOT_FOUND, store.details("feature").errorCode)
        assertFalse("same context is a no-op", store.resetForContextSwitch(gen(9, true), "C"))
        assertFalse(store.isEnabled("feature"))
    }
}
