package com.quonfig.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `eval-with-context` envelope decoder (plan section 7 "Response handling",
 * TDD step 2). Port of sdk-swift `ConfigDecoderTests.swift`, against the same
 * source-derived fixture.
 */
class EnvelopeDecoderTest {
    private fun fixture(): String = Fixtures.text("eval-with-context.response.json")

    private fun decode(body: String) = EnvelopeDecoder.decode(body)

    private fun withEvaluations(edit: (JSONObject) -> Unit): String {
        val root = JSONObject(fixture())
        edit(root.getJSONObject("evaluations"))
        return root.toString()
    }

    @Test
    fun envelopeDecodesFromPinnedFixture() {
        val decoded = decode(fixture())
        val env = decoded.envelope
        assertEquals(emptyList<String>(), decoded.droppedKeys)
        assertEquals(5, env.evaluations.size)
        assertEquals("a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4", env.meta.version)
        assertEquals("production", env.meta.environment)
        assertNull(env.meta.workspaceId)
        assertEquals("absent generation defaults to 0", 0L, env.meta.generation)

        val stat = env.evaluations.getValue("new-checkout")
        assertEquals(EvaluationReason.STATIC, stat.reason)
        assertEquals("bool", stat.value.type)
        assertEquals(JsonValue.Bool(true), stat.value.value)
        assertEquals("cfg_01HZX9K2QJ4RM8N3VP7T6WAB", stat.configId)
        assertEquals("feature_flag", stat.configType)
        assertEquals("bool", stat.valueType)
        assertNull(stat.ruleIndex)
        assertNull(stat.weightedValueIndex)

        val target = env.evaluations.getValue("button-color")
        assertEquals(EvaluationReason.TARGETING_MATCH, target.reason)
        assertEquals(0, target.ruleIndex)
        assertNull(target.weightedValueIndex)
        assertEquals(JsonValue.Str("green"), target.value.value)

        val split = env.evaluations.getValue("checkout-experiment")
        assertEquals(EvaluationReason.SPLIT, split.reason)
        assertEquals(1, split.ruleIndex)
        assertEquals(2, split.weightedValueIndex)

        assertEquals(
            "int stays exact, not double",
            JsonValue.IntV(250),
            env.evaluations
                .getValue("rate-limit")
                .value.value,
        )

        val pricing =
            env.evaluations
                .getValue("pricing")
                .value.value as JsonValue.Obj
        assertEquals(JsonValue.Str("USD"), pricing.value["currency"])
        assertEquals(JsonValue.Bool(true), pricing.value["trial"])
        assertEquals(JsonValue.Arr(listOf(JsonValue.IntV(9), JsonValue.IntV(29), JsonValue.IntV(99))), pricing.value["tiers"])
    }

    /** Removing any server-optional field must not break decoding (Flagsmith #70, Unleash #83). */
    @Test
    fun fieldStripEveryOptionalDecodes() {
        for (field in listOf("reason", "ruleIndex", "weightedValueIndex")) {
            val body =
                withEvaluations { evals ->
                    for (k in evals.keys()) evals.getJSONObject(k).remove(field)
                }
            val env = decode(body)
            assertEquals("stripping $field", 5, env.envelope.evaluations.size)
        }
        val root = JSONObject(fixture())
        root.getJSONObject("meta").put("workspaceId", "ws_injected").put("generation", 42)
        val withMeta = decode(root.toString()).envelope.meta
        assertEquals("ws_injected", withMeta.workspaceId)
        assertEquals(42L, withMeta.generation)
    }

    @Test
    fun nullOptionalsDecodeAsAbsent() {
        val body =
            withEvaluations { evals ->
                evals.getJSONObject("button-color").put("ruleIndex", JSONObject.NULL).put("reason", JSONObject.NULL)
            }
        val root = JSONObject(body)
        root.getJSONObject("meta").put("generation", JSONObject.NULL).put("workspaceId", JSONObject.NULL)
        val env = decode(root.toString()).envelope
        val e = env.evaluations.getValue("button-color")
        assertNull(e.ruleIndex)
        assertNull(e.reason)
        assertEquals(0L, env.meta.generation)
        assertNull(env.meta.workspaceId)
    }

    @Test
    fun unknownReasonDecodesAsError() {
        val body = withEvaluations { it.getJSONObject("new-checkout").put("reason", "QUANTUM_SUPERPOSITION") }
        assertEquals(
            EvaluationReason.ERROR,
            decode(body)
                .envelope.evaluations
                .getValue("new-checkout")
                .reason,
        )
    }

    @Test
    fun reasonWireMapping() {
        assertEquals(EvaluationReason.STATIC, EvaluationReason.fromWire("STATIC"))
        assertEquals(EvaluationReason.TARGETING_MATCH, EvaluationReason.fromWire("TARGETING_MATCH"))
        assertEquals(EvaluationReason.SPLIT, EvaluationReason.fromWire("SPLIT"))
        assertEquals(EvaluationReason.DEFAULT, EvaluationReason.fromWire("DEFAULT"))
        assertEquals(EvaluationReason.ERROR, EvaluationReason.fromWire("ERROR"))
        assertEquals(EvaluationReason.ERROR, EvaluationReason.fromWire("totally-unknown"))
    }

    /** One malformed entry is dropped and reported; the rest load (qfg-goi1.2.26). */
    @Test
    fun malformedEntriesAreDroppedPerKey() {
        val body =
            withEvaluations { evals ->
                evals.getJSONObject("new-checkout").put("value", JSONObject.NULL)
                evals.put("missing-fields", JSONObject().put("value", JSONObject().put("type", "bool").put("value", true)))
                evals.put("not-an-object", "nope")
                evals.put("numeric-config-id", JSONObject(evals.getJSONObject("rate-limit").toString()).put("configId", 7))
                evals.put("fractional-rule-index", JSONObject(evals.getJSONObject("button-color").toString()).put("ruleIndex", 1.5))
                evals.put("string-rule-index", JSONObject(evals.getJSONObject("button-color").toString()).put("ruleIndex", "0"))
                evals.put(
                    "numeric-type",
                    JSONObject(evals.getJSONObject("rate-limit").toString()).put("value", JSONObject().put("type", 3)),
                )
            }
        val decoded = decode(body)
        assertEquals(setOf("button-color", "rate-limit", "checkout-experiment", "pricing"), decoded.envelope.evaluations.keys)
        assertEquals(
            listOf(
                "fractional-rule-index",
                "missing-fields",
                "new-checkout",
                "not-an-object",
                "numeric-config-id",
                "numeric-type",
                "string-rule-index",
            ),
            decoded.droppedKeys.sorted(),
        )
    }

    @Test
    fun missingOrNullInnerValueAndTypeDecode() {
        val body =
            withEvaluations { evals ->
                evals.getJSONObject("new-checkout").put("value", JSONObject().put("type", "bool"))
                evals.getJSONObject("rate-limit").put("value", JSONObject().put("type", "int").put("value", JSONObject.NULL))
                evals.getJSONObject("button-color").put("value", JSONObject().put("value", "x"))
            }
        val env = decode(body).envelope
        assertEquals(WireValue("bool", null), env.evaluations.getValue("new-checkout").value)
        assertEquals(WireValue("int", null), env.evaluations.getValue("rate-limit").value)
        assertEquals(WireValue("", JsonValue.Str("x")), env.evaluations.getValue("button-color").value)
    }

    @Test
    fun envelopeLevelFailuresThrow() {
        for (bad in listOf(
            "not json",
            "[]",
            JSONObject(fixture()).put("evaluations", "nope").toString(),
            JSONObject(fixture()).apply { remove("evaluations") }.toString(),
            JSONObject(fixture()).apply { remove("meta") }.toString(),
            JSONObject(fixture()).apply { getJSONObject("meta").remove("version") }.toString(),
            JSONObject(fixture()).apply { getJSONObject("meta").put("generation", "7") }.toString(),
        )) {
            assertThrows(bad, EnvelopeDecodeException::class.java) { decode(bad) }
        }
    }

    /** Number shapes from both org.json flavours (Android: Double/Long; JVM test jar: BigDecimal/BigInteger). */
    @Test
    fun numbersKeepIntDistinctFromDouble() {
        val body =
            """
            {"evaluations":{
              "i":{"value":{"type":"int","value":42},"configId":"c","configType":"config","valueType":"int"},
              "neg":{"value":{"type":"int","value":-9007199254740993},"configId":"c","configType":"config","valueType":"int"},
              "d":{"value":{"type":"double","value":3.5},"configId":"c","configType":"config","valueType":"double"},
              "whole":{"value":{"type":"double","value":3.0},"configId":"c","configType":"config","valueType":"double"},
              "exp":{"value":{"type":"double","value":1e300},"configId":"c","configType":"config","valueType":"double"},
              "huge":{"value":{"type":"int","value":123456789012345678901234567890},"configId":"c","configType":"config","valueType":"int"},
              "list":{"value":{"type":"string_list","value":["a",null,1]},"configId":"c","configType":"config","valueType":"string_list"}
            },"meta":{"version":"v","environment":"e","generation":9007199254740993}}
            """.trimIndent()
        val env = decode(body).envelope

        fun v(k: String) =
            env.evaluations
                .getValue(k)
                .value.value
        assertEquals(JsonValue.IntV(42), v("i"))
        assertEquals(JsonValue.IntV(-9_007_199_254_740_993), v("neg"))
        assertEquals(JsonValue.Dbl(3.5), v("d"))
        assertEquals(JsonValue.Dbl(3.0), v("whole"))
        assertEquals(JsonValue.Dbl(1e300), v("exp"))
        assertTrue("an int beyond Long is a double, never wrapped", v("huge") is JsonValue.Dbl)
        assertEquals(JsonValue.Arr(listOf(JsonValue.Str("a"), JsonValue.Null, JsonValue.IntV(1))), v("list"))
        assertEquals(9_007_199_254_740_993L, env.meta.generation)
    }

    @Test
    fun jsonValueToPlainKotlinValues() {
        val v =
            JsonValue.Obj(
                mapOf(
                    "a" to JsonValue.IntV(1),
                    "b" to JsonValue.Arr(listOf(JsonValue.Dbl(1.5), JsonValue.Null, JsonValue.Bool(true), JsonValue.Str("s"))),
                ),
            )
        assertEquals(mapOf("a" to 1L, "b" to listOf(1.5, null, true, "s")), v.toPlain())
    }

    /**
     * Android's platform org.json hands back Integer, Long and Double (never
     * BigInteger/BigDecimal). Build the tree with those boxed types directly so
     * the Android number path runs on the JVM too.
     */
    @Test
    fun androidOrgJsonNumberShapesDecode() {
        fun entry(
            type: String,
            value: Any,
        ) = JSONObject()
            .put("value", JSONObject().put("type", type).put("value", value))
            .put("configId", "c")
            .put("configType", "config")
            .put("valueType", type)
            .put("ruleIndex", Integer.valueOf(1))
        val root =
            JSONObject()
                .put(
                    "evaluations",
                    JSONObject()
                        .put("i", entry("int", Integer.valueOf(42)))
                        .put("l", entry("int", java.lang.Long.valueOf(-9_007_199_254_740_993L)))
                        .put("d", entry("double", java.lang.Double.valueOf(3.5)))
                        .put("whole", entry("double", java.lang.Double.valueOf(3.0)))
                        .put("huge", entry("int", java.lang.Double.valueOf(1.2345678901234568e29))),
                ).put("meta", JSONObject().put("version", "v").put("environment", "e").put("generation", java.lang.Long.valueOf(7L)))
        val env = EnvelopeDecoder.decode(root).envelope

        fun v(k: String) =
            env.evaluations
                .getValue(k)
                .value.value
        assertEquals(JsonValue.IntV(42), v("i"))
        assertEquals(JsonValue.IntV(-9_007_199_254_740_993), v("l"))
        assertEquals(JsonValue.Dbl(3.5), v("d"))
        assertEquals(JsonValue.Dbl(3.0), v("whole"))
        assertEquals(JsonValue.Dbl(1.2345678901234568e29), v("huge"))
        assertEquals(1, env.evaluations.getValue("i").ruleIndex)
        assertEquals(7L, env.meta.generation)
    }
}
