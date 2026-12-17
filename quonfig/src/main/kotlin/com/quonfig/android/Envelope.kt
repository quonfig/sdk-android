package com.quonfig.android

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger

/**
 * The OpenFeature-style resolution reason. The server sends `STATIC`,
 * `TARGETING_MATCH` and `SPLIT`; the SDK adds `DEFAULT` and `ERROR`. An unknown
 * wire value decodes to [ERROR] rather than failing (mirrors sdk-swift).
 */
public enum class EvaluationReason {
    STATIC,
    TARGETING_MATCH,
    SPLIT,
    DEFAULT,
    ERROR,
    ;

    internal companion object {
        fun fromWire(raw: String): EvaluationReason = entries.firstOrNull { it.name == raw } ?: ERROR
    }
}

/**
 * A lossless JSON value graph for the polymorphic wire `value.value`. Integers
 * stay distinct from doubles so the `int` getter is exact (sdk-swift
 * `QuonfigJSONValue`).
 */
internal sealed class JsonValue {
    object Null : JsonValue() {
        override fun toString(): String = "Null"
    }

    data class Bool(
        val value: Boolean,
    ) : JsonValue()

    data class IntV(
        val value: Long,
    ) : JsonValue()

    data class Dbl(
        val value: Double,
    ) : JsonValue()

    data class Str(
        val value: String,
    ) : JsonValue()

    data class Arr(
        val value: List<JsonValue>,
    ) : JsonValue()

    data class Obj(
        val value: Map<String, JsonValue>,
    ) : JsonValue()

    /** Plain Kotlin values: null, Boolean, Long, Double, String, List, Map. */
    fun toPlain(): Any? =
        when (this) {
            Null -> null
            is Bool -> value
            is IntV -> value
            is Dbl -> value
            is Str -> value
            is Arr -> value.map { it.toPlain() }
            is Obj -> value.mapValues { it.value.toPlain() }
        }
}

/** The wire `{ type, value }` pair. `type` is `""` and `value` null when absent. */
internal data class WireValue(
    val type: String,
    val value: JsonValue?,
)

/** One entry of the envelope (api-delivery `EvalResult`). */
internal data class Evaluation(
    val value: WireValue,
    val configId: String,
    val configType: String,
    val valueType: String,
    /** Null when absent on the wire; callers treat that as STATIC. */
    val reason: EvaluationReason?,
    val ruleIndex: Int?,
    val weightedValueIndex: Int?,
)

/** Envelope metadata. `generation` is 0 when absent (pre-watermark server). */
internal data class EvalMeta(
    val version: String,
    val environment: String,
    val workspaceId: String? = null,
    val generation: Long = 0,
)

/** The `eval-with-context` response envelope. */
internal data class EvalEnvelope(
    val evaluations: Map<String, Evaluation>,
    val meta: EvalMeta,
)

/** A decoded envelope plus the keys whose entries were malformed and dropped. */
internal data class DecodedEnvelope(
    val envelope: EvalEnvelope,
    val droppedKeys: List<String>,
)

internal class EnvelopeDecodeException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Decodes the `eval-with-context` body with the platform `org.json`.
 *
 * Every optional is read only if present (null counts as absent). Entries
 * decode per key: a malformed entry is dropped and reported in
 * [DecodedEnvelope.droppedKeys], the rest load. A body that is not an object,
 * a non-object `evaluations` or a malformed `meta` fails the whole envelope.
 */
internal object EnvelopeDecoder {
    fun decode(body: String): DecodedEnvelope {
        val root =
            try {
                JSONObject(body)
            } catch (e: JSONException) {
                throw EnvelopeDecodeException("envelope is not a JSON object", e)
            }
        return decode(root)
    }

    /** Decode an already-parsed body (also lets tests build Android-flavoured number trees). */
    fun decode(root: JSONObject): DecodedEnvelope {
        val evaluations = root.opt("evaluations") as? JSONObject ?: throw EnvelopeDecodeException("evaluations is not an object")
        val meta =
            try {
                decodeMeta(root.opt("meta") as? JSONObject ?: throw Malformed("meta is not an object"))
            } catch (e: Malformed) {
                throw EnvelopeDecodeException(e.message ?: "malformed meta")
            }
        val decoded = LinkedHashMap<String, Evaluation>()
        val dropped = ArrayList<String>()
        for (key in evaluations.keys()) {
            try {
                decoded[key] = decodeEvaluation(evaluations.opt(key))
            } catch (e: Malformed) {
                dropped.add(key)
            }
        }
        return DecodedEnvelope(EvalEnvelope(decoded, meta), dropped)
    }

    private class Malformed(
        message: String,
    ) : Exception(message)

    private fun decodeMeta(o: JSONObject): EvalMeta =
        EvalMeta(
            version = requiredString(o, "version"),
            environment = requiredString(o, "environment"),
            workspaceId = optionalString(o, "workspaceId"),
            generation = optionalLong(o, "generation") ?: 0,
        )

    private fun decodeEvaluation(raw: Any?): Evaluation {
        val o = raw as? JSONObject ?: throw Malformed("entry is not an object")
        val wire = o.opt("value") as? JSONObject ?: throw Malformed("value is not an object")
        val type = optionalString(wire, "type") ?: ""
        val value = present(wire, "value")?.let(::toJsonValue)
        return Evaluation(
            value = WireValue(type, value),
            configId = requiredString(o, "configId"),
            configType = requiredString(o, "configType"),
            valueType = requiredString(o, "valueType"),
            reason = optionalString(o, "reason")?.let(EvaluationReason::fromWire),
            ruleIndex = optionalInt(o, "ruleIndex"),
            weightedValueIndex = optionalInt(o, "weightedValueIndex"),
        )
    }

    /** The member's value, or null when absent or JSON null. */
    private fun present(
        o: JSONObject,
        name: String,
    ): Any? = o.opt(name).takeUnless { it == null || it == JSONObject.NULL }

    private fun requiredString(
        o: JSONObject,
        name: String,
    ): String = present(o, name) as? String ?: throw Malformed("$name is not a string")

    private fun optionalString(
        o: JSONObject,
        name: String,
    ): String? {
        val v = present(o, name) ?: return null
        return v as? String ?: throw Malformed("$name is not a string")
    }

    private fun optionalLong(
        o: JSONObject,
        name: String,
    ): Long? {
        val v = present(o, name) ?: return null
        val n = v as? Number ?: throw Malformed("$name is not a number")
        return when (val j = number(n)) {
            is JsonValue.IntV -> j.value
            is JsonValue.Dbl -> safeWholeLong(j.value) ?: throw Malformed("$name is not an integer")
            else -> throw Malformed("$name is not an integer")
        }
    }

    private fun optionalInt(
        o: JSONObject,
        name: String,
    ): Int? {
        val l = optionalLong(o, name) ?: return null
        if (l < Int.MIN_VALUE || l > Int.MAX_VALUE) throw Malformed("$name is out of range")
        return l.toInt()
    }

    private fun toJsonValue(v: Any?): JsonValue =
        when (v) {
            null, JSONObject.NULL -> JsonValue.Null
            is Boolean -> JsonValue.Bool(v)
            is String -> JsonValue.Str(v)
            is Number -> number(v)
            is JSONArray -> JsonValue.Arr((0 until v.length()).map { toJsonValue(v.opt(it)) })
            is JSONObject -> {
                val m = LinkedHashMap<String, JsonValue>()
                for (k in v.keys()) m[k] = toJsonValue(v.opt(k))
                JsonValue.Obj(m)
            }
            else -> throw Malformed("unsupported JSON value")
        }

    /**
     * Normalizes both org.json flavours: Android returns Integer/Long/Double;
     * the JVM test jar returns BigInteger/BigDecimal for large or decimal input.
     * An integer outside Long becomes a double (never wrapped).
     */
    private fun number(n: Number): JsonValue =
        when (n) {
            is Int, is Long, is Short, is Byte -> JsonValue.IntV(n.toLong())
            is BigInteger -> if (n.bitLength() < 64) JsonValue.IntV(n.toLong()) else JsonValue.Dbl(n.toDouble())
            is BigDecimal -> JsonValue.Dbl(n.toDouble())
            else -> JsonValue.Dbl(n.toDouble())
        }
}

/** The largest integer a double holds exactly (2^53 - 1). */
internal const val MAX_SAFE_INTEGER: Double = 9_007_199_254_740_991.0

/** A double as a Long only when finite, whole and within +/-(2^53 - 1). Never truncates. */
internal fun safeWholeLong(d: Double): Long? {
    if (d.isNaN() || d.isInfinite() || d != Math.rint(d) || Math.abs(d) > MAX_SAFE_INTEGER) return null
    return d.toLong()
}
