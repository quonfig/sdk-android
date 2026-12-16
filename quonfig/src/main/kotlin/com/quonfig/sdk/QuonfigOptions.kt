package com.quonfig.sdk

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Client options (sdk-swift `Configuration`). Build with [Builder]; Java callers
 * use the `*Millis` setters, because `kotlin.time.Duration` is a value class
 * Java cannot construct.
 *
 * The telemetry options from plan section 6 join it with the PR that uses
 * them. The cache size is an internal constant (K7), not an option.
 */
public class QuonfigOptions internal constructor(
    builder: Builder,
) {
    /** The frontend SDK key (`qf_pk_...`). */
    public val sdkKey: String = builder.sdkKey

    /** Base domain for the derived hosts (`primary.<domain>`, `secondary.<domain>`). Default `quonfig.com`. */
    public val domain: String = builder.domain

    /** Explicit API base URLs, in failover order. Null derives them from [domain]. */
    public val apiUrls: List<String>? = builder.apiUrls

    /** How often to refetch while in the foreground. Zero or negative disables polling. Default 60s. */
    internal val pollInterval: Duration = builder.pollInterval

    /** Where SDK log lines go. Null logs to `android.util.Log` with tag `Quonfig`. */
    public val logSink: QuonfigLogSink? = builder.logSink

    /** How much of the context api-delivery records for the context explorer. Default [CollectContextMode.PERIODIC_EXAMPLE]. */
    public val collectContextMode: CollectContextMode = builder.collectContextMode

    /**
     * Per-request timeout (sdk-swift `requestTimeout`): the connect and the
     * idle read limit of one request. Default 10s.
     */
    @get:JvmSynthetic
    public val requestTimeout: Duration = builder.requestTimeout

    /** [requestTimeout] in milliseconds (Java). */
    public val requestTimeoutMillis: Long get() = requestTimeout.inWholeMilliseconds

    /**
     * Overall timeout of one request, end to end (sdk-swift `resourceTimeout`).
     * It also bounds a slow-drip body that the per-request timeout misses. Default 30s.
     */
    @get:JvmSynthetic
    public val resourceTimeout: Duration = builder.resourceTimeout

    /** [resourceTimeout] in milliseconds (Java). */
    public val resourceTimeoutMillis: Long get() = resourceTimeout.inWholeMilliseconds

    /**
     * Extra headers, called for every request. Default: none. As in sdk-swift,
     * a header here replaces the SDK's `Authorization`, `User-Agent` or `Accept`
     * of the same name; `If-None-Match` is always the SDK's.
     */
    public val customHeaders: QuonfigHeadersProvider = builder.customHeaders

    /** Fluent builder. */
    public class Builder(
        internal val sdkKey: String,
    ) {
        internal var domain: String = DEFAULT_DOMAIN
        internal var apiUrls: List<String>? = null
        internal var pollInterval: Duration = DEFAULT_POLL_INTERVAL
        internal var logSink: QuonfigLogSink? = null
        internal var collectContextMode: CollectContextMode = CollectContextMode.PERIODIC_EXAMPLE
        internal var requestTimeout: Duration = DEFAULT_REQUEST_TIMEOUT
        internal var resourceTimeout: Duration = DEFAULT_RESOURCE_TIMEOUT
        internal var customHeaders: QuonfigHeadersProvider = NO_HEADERS

        /** Base domain, for example `quonfig-staging.com`. */
        public fun domain(domain: String): Builder = apply { this.domain = domain }

        /**
         * Explicit API base URLs, in failover order. They replace the derived
         * primary and secondary; a single URL disables automatic failover.
         * The list must not be empty.
         */
        public fun apiUrls(urls: List<String>): Builder =
            apply {
                require(urls.isNotEmpty()) { "apiUrls must name at least one URL" }
                this.apiUrls = urls.toList()
            }

        /** Poll interval. Zero or negative disables polling. */
        @JvmSynthetic
        public fun pollInterval(interval: Duration): Builder = apply { this.pollInterval = interval }

        /** Poll interval in milliseconds (Java). Zero or negative disables polling. */
        public fun pollIntervalMillis(millis: Long): Builder = apply { this.pollInterval = millis.milliseconds }

        /** Where SDK log lines go. Null logs to `android.util.Log`. */
        public fun logSink(sink: QuonfigLogSink?): Builder = apply { this.logSink = sink }

        /** How much of the context api-delivery records. */
        public fun collectContextMode(mode: CollectContextMode): Builder = apply { this.collectContextMode = mode }

        /** Per-request timeout. Must be positive. */
        @JvmSynthetic
        public fun requestTimeout(timeout: Duration): Builder =
            apply {
                require(timeout.isPositive()) { "requestTimeout must be positive" }
                this.requestTimeout = timeout
            }

        /** Per-request timeout in milliseconds (Java). Must be positive. */
        public fun requestTimeoutMillis(millis: Long): Builder = requestTimeout(millis.milliseconds)

        /** Overall per-request timeout. Must be positive. */
        @JvmSynthetic
        public fun resourceTimeout(timeout: Duration): Builder =
            apply {
                require(timeout.isPositive()) { "resourceTimeout must be positive" }
                this.resourceTimeout = timeout
            }

        /** Overall per-request timeout in milliseconds (Java). Must be positive. */
        public fun resourceTimeoutMillis(millis: Long): Builder = resourceTimeout(millis.milliseconds)

        /** Extra headers, called for every request. */
        public fun customHeaders(provider: QuonfigHeadersProvider): Builder = apply { this.customHeaders = provider }

        /** The options. */
        public fun build(): QuonfigOptions = QuonfigOptions(this)
    }

    internal companion object {
        val DEFAULT_POLL_INTERVAL: Duration = 60.seconds
        val DEFAULT_REQUEST_TIMEOUT: Duration = 10.seconds
        val DEFAULT_RESOURCE_TIMEOUT: Duration = 30.seconds
        val NO_HEADERS: QuonfigHeadersProvider = QuonfigHeadersProvider { emptyMap() }
    }
}
