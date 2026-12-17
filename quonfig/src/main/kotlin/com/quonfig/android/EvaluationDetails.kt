package com.quonfig.android

/**
 * A typed config value as returned by `details`. Mirrors sdk-swift
 * `QuonfigValue`: one case per wire type. A `duration` read returns its ISO-8601
 * string as [Str].
 */
public sealed interface QuonfigValue {
    /** A bool value. */
    public data class Bool(
        val value: Boolean,
    ) : QuonfigValue

    /** A 64-bit integer value. */
    public data class IntV(
        val value: Long,
    ) : QuonfigValue

    /** A double value. */
    public data class Dbl(
        val value: Double,
    ) : QuonfigValue

    /** A string value (string, log_level and duration configs). */
    public data class Str(
        val value: String,
    ) : QuonfigValue

    /** A string-list value. */
    public data class StrList(
        val value: List<String>,
    ) : QuonfigValue

    /**
     * A JSON value as plain Kotlin values: `Map<String, Any?>`, `List<Any?>`,
     * `String`, `Long`, `Double`, `Boolean` or null. Never `org.json` types.
     */
    public data class Json(
        val value: Any?,
    ) : QuonfigValue

    /** A stored value of null. */
    public data object Null : QuonfigValue
}

/**
 * OpenFeature-style resolution details for one key (sdk-swift
 * `EvaluationDetails`). `variant` is `static`, `targeting:<i>`, `split:<i>` or
 * `default`, byte-for-byte as the other SDKs.
 */
public data class EvaluationDetails(
    val value: QuonfigValue?,
    val reason: EvaluationReason,
    val ruleIndex: Int?,
    val weightedValueIndex: Int?,
    val variant: String,
    val configId: String?,
    val configType: String?,
    /** Why no value was returned when [reason] is [EvaluationReason.ERROR]; null on success. */
    val errorCode: EvaluationErrorCode?,
)

/** OpenFeature error codes carried by [EvaluationDetails.errorCode]. */
public enum class EvaluationErrorCode {
    /** The stored value is not of the requested type, or is malformed. */
    TYPE_MISMATCH,

    /** The key is not in the resolved config. */
    FLAG_NOT_FOUND,

    /** No config has been loaded yet. */
    PROVIDER_NOT_READY,
}

/** The value type a typed `details` read asks for. Same seven cases as sdk-swift. */
public enum class QuonfigValueType(
    internal val wireName: String,
) {
    BOOL("bool"),
    INT("int"),
    DOUBLE("double"),
    STRING("string"),
    STRING_LIST("string_list"),
    DURATION("duration"),
    JSON("json"),
}

/**
 * Log levels for the SDK's own log lines and the log-level gate, lowest to
 * highest. The order matches sdk-go `logLevelOrder` (TRACE=0 .. FATAL=5), so a
 * threshold set in a `log_level` config means the same thing in every SDK.
 */
public enum class QuonfigLogLevel {
    TRACE,
    DEBUG,
    INFO,
    WARN,
    ERROR,
    FATAL,
    ;

    /** The upper-case wire name, as a `log_level` config stores it. */
    public val wireName: String get() = name

    /** Holds [fromWire]. */
    public companion object {
        /**
         * Parse a wire value case-insensitively, also accepting `WARNING` and
         * `CRITICAL`. Null for an unknown value, which the gate treats as "no
         * threshold" (log everything), as sdk-go does.
         */
        @JvmStatic
        public fun fromWire(raw: String): QuonfigLogLevel? =
            when (raw.trim().uppercase(java.util.Locale.ROOT)) {
                "TRACE" -> TRACE
                "DEBUG" -> DEBUG
                "INFO" -> INFO
                "WARN", "WARNING" -> WARN
                "ERROR" -> ERROR
                "FATAL", "CRITICAL" -> FATAL
                else -> null
            }
    }
}

/** Receives the SDK's log lines. The default writes to `android.util.Log` with tag `Quonfig`. */
public fun interface QuonfigLogSink {
    /** Emit one line. */
    public fun emit(
        level: QuonfigLogLevel,
        message: String,
    )
}
