package com.quonfig.android

import java.util.Collections

/**
 * A scalar context attribute value. Quonfig contexts are flat per context type:
 * only scalars and string lists match operators. Mirrors sdk-swift `ContextValue`.
 */
public sealed interface ContextValue {
    /** A string attribute. */
    public data class Str(
        val value: String,
    ) : ContextValue

    /** A 64-bit integer attribute. */
    public data class IntV(
        val value: Long,
    ) : ContextValue

    /** A double attribute. NaN and infinities are sent as JSON `null`. */
    public data class Dbl(
        val value: Double,
    ) : ContextValue

    /** A boolean attribute. */
    public data class Bool(
        val value: Boolean,
    ) : ContextValue

    /** A list-of-strings attribute. */
    public data class StrList(
        val value: List<String>,
    ) : ContextValue

    /** Java-friendly factories. */
    public companion object {
        /** A string value. */
        @JvmStatic
        public fun of(value: String): ContextValue = Str(value)

        /** An integer value. */
        @JvmStatic
        public fun of(value: Long): ContextValue = IntV(value)

        /** A double value. */
        @JvmStatic
        public fun of(value: Double): ContextValue = Dbl(value)

        /** A boolean value. */
        @JvmStatic
        public fun of(value: Boolean): ContextValue = Bool(value)

        /** A string-list value. */
        @JvmStatic
        public fun of(value: List<String>): ContextValue = StrList(value.toList())
    }
}

/**
 * The evaluation context: context type (for example `user`, `device`) to its
 * attributes. Mirrors sdk-swift `QuonfigContext`. Immutable; the maps passed in
 * are copied.
 *
 * Give each context type a `key` attribute: targeting rules match a context by
 * `<type>.key`.
 */
public class QuonfigContext(
    contexts: Map<String, Map<String, ContextValue>>,
) {
    /**
     * Context type to attributes. A deep, unmodifiable copy: Java callers that
     * see `java.util.Map` get [UnsupportedOperationException] on mutation, and
     * string lists are copied, so the fingerprint can never change after construction.
     */
    public val contexts: Map<String, Map<String, ContextValue>> =
        Collections.unmodifiableMap(
            contexts.entries.associate { (type, attrs) ->
                type to
                    Collections.unmodifiableMap(
                        attrs.entries.associate { (k, v) ->
                            k to
                                (if (v is ContextValue.StrList) ContextValue.StrList(Collections.unmodifiableList(v.value.toList())) else v)
                        },
                    )
            },
        )

    override fun equals(other: Any?): Boolean = other is QuonfigContext && other.contexts == contexts

    override fun hashCode(): Int = contexts.hashCode()

    override fun toString(): String = "QuonfigContext(types=${contexts.keys.sorted()})"

    /**
     * Builds a [QuonfigContext].
     *
     * Java: `new QuonfigContext.Builder().put("user", "key", "u1").put("user", "age", 42L).build()`.
     * Kotlin: `QuonfigContext.Builder().context("user") { put("key", "u1") }.build()`.
     */
    public class Builder {
        private val contexts = LinkedHashMap<String, LinkedHashMap<String, ContextValue>>()

        /** Set a string attribute. */
        public fun put(
            type: String,
            key: String,
            value: String,
        ): Builder = putValue(type, key, ContextValue.Str(value))

        /** Set an integer attribute. */
        public fun put(
            type: String,
            key: String,
            value: Long,
        ): Builder = putValue(type, key, ContextValue.IntV(value))

        /** Set an integer attribute from a Kotlin `Int` (Java's `int` already widens to `long`). */
        @JvmSynthetic
        public fun put(
            type: String,
            key: String,
            value: Int,
        ): Builder = putValue(type, key, ContextValue.IntV(value.toLong()))

        /** Set a double attribute. */
        public fun put(
            type: String,
            key: String,
            value: Double,
        ): Builder = putValue(type, key, ContextValue.Dbl(value))

        /** Set a boolean attribute. */
        public fun put(
            type: String,
            key: String,
            value: Boolean,
        ): Builder = putValue(type, key, ContextValue.Bool(value))

        /** Set a string-list attribute. */
        public fun put(
            type: String,
            key: String,
            value: List<String>,
        ): Builder = putValue(type, key, ContextValue.StrList(value.toList()))

        /** Set an attribute from a [ContextValue]. */
        public fun putValue(
            type: String,
            key: String,
            value: ContextValue,
        ): Builder {
            contexts.getOrPut(type) { LinkedHashMap() }[key] = value
            return this
        }

        /** Kotlin DSL: set the attributes of one context type. */
        @JvmSynthetic
        public fun context(
            type: String,
            block: Attributes.() -> Unit,
        ): Builder {
            Attributes(this, type).block()
            return this
        }

        /** Build the immutable context. */
        public fun build(): QuonfigContext = QuonfigContext(contexts)
    }

    /** The receiver of [Builder.context]: attributes of one context type. */
    public class Attributes internal constructor(
        private val builder: Builder,
        private val type: String,
    ) {
        /** Set a string attribute. */
        public fun put(
            key: String,
            value: String,
        ) {
            builder.put(type, key, value)
        }

        /** Set an integer attribute. */
        public fun put(
            key: String,
            value: Long,
        ) {
            builder.put(type, key, value)
        }

        /** Set an integer attribute from a Kotlin `Int`. */
        @JvmSynthetic
        public fun put(
            key: String,
            value: Int,
        ) {
            builder.put(type, key, value.toLong())
        }

        /** Set a double attribute. */
        public fun put(
            key: String,
            value: Double,
        ) {
            builder.put(type, key, value)
        }

        /** Set a boolean attribute. */
        public fun put(
            key: String,
            value: Boolean,
        ) {
            builder.put(type, key, value)
        }

        /** Set a string-list attribute. */
        public fun put(
            key: String,
            value: List<String>,
        ) {
            builder.put(type, key, value)
        }
    }
}

/**
 * Turns a context into the cache-key fingerprint string. Injectable because the
 * default (SHA-256 of the canonical context JSON) is wrong for some apps, such
 * as anonymous users keyed by a rotating id (Statsig `customCacheKey` lesson).
 */
public fun interface ContextFingerprintFn {
    /** The fingerprint of [context]. */
    public fun fingerprint(context: QuonfigContext): String

    /** Holds the default. */
    public companion object {
        /** SHA-256 hex of the canonical context JSON. */
        @JvmField
        public val DEFAULT: ContextFingerprintFn = ContextFingerprintFn { it.defaultFingerprint() }
    }
}
