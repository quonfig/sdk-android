package com.quonfig.android

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Client options (sdk-swift `Configuration`). Build with [Builder]; Java callers
 * use the `*Millis` setters, because `kotlin.time.Duration` is a value class
 * Java cannot construct.
 *
 * The cache size is an internal constant (K7), not an option.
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

    /** Explicit telemetry base URL. Null derives `https://telemetry.<domain>`. */
    public val telemetryUrl: String? = builder.telemetryUrl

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

    /**
     * Whether to send evaluation summaries (per-flag read counts) to
     * api-telemetry. Default true. Context shapes and example contexts are
     * never sent by the client: api-delivery records them from [collectContextMode].
     */
    public val collectEvaluationSummaries: Boolean = builder.collectEvaluationSummaries

    /** Telemetry flush interval: one evaluation-summary window per tick. Default 60s. */
    @get:JvmSynthetic
    public val telemetryFlushInterval: Duration = builder.telemetryFlushInterval

    /** [telemetryFlushInterval] in milliseconds (Java). */
    public val telemetryFlushIntervalMillis: Long get() = telemetryFlushInterval.inWholeMilliseconds

    /** Overall deadline of one telemetry POST (the connect limit is 5s). Default 15s. */
    @get:JvmSynthetic
    public val telemetryTimeout: Duration = builder.telemetryTimeout

    /** [telemetryTimeout] in milliseconds (Java). */
    public val telemetryTimeoutMillis: Long get() = telemetryTimeout.inWholeMilliseconds

    /** Cap on the on-disk retained telemetry queue, in batches; oldest is dropped. Default 5. */
    public val telemetryMaxRetainedBatches: Int = builder.telemetryMaxRetainedBatches

    /** Cap on the on-disk retained telemetry queue, in bytes; oldest is dropped. Default 524288 (512KB). */
    public val telemetryMaxRetainedBytes: Int = builder.telemetryMaxRetainedBytes

    /** A retained telemetry batch older than this is discarded. Default 5 minutes. */
    @get:JvmSynthetic
    public val telemetryMaxRetainedAge: Duration = builder.telemetryMaxRetainedAge

    /** [telemetryMaxRetainedAge] in milliseconds (Java). */
    public val telemetryMaxRetainedAgeMillis: Long get() = telemetryMaxRetainedAge.inWholeMilliseconds

    /** Cap on distinct evaluation counters in one window; new ones past it are dropped. Default 10000. */
    public val telemetryMaxEvaluationSummaries: Int = builder.telemetryMaxEvaluationSummaries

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
        internal var telemetryUrl: String? = null
        internal var collectEvaluationSummaries: Boolean = true
        internal var telemetryFlushInterval: Duration = TelemetryPolicy.DEFAULT_FLUSH_INTERVAL
        internal var telemetryTimeout: Duration = TelemetryPolicy.DEFAULT_TIMEOUT
        internal var telemetryMaxRetainedBatches: Int = TelemetryPolicy.DEFAULT_MAX_RETAINED_BATCHES
        internal var telemetryMaxRetainedBytes: Int = TelemetryPolicy.DEFAULT_MAX_RETAINED_BYTES
        internal var telemetryMaxRetainedAge: Duration = TelemetryPolicy.DEFAULT_MAX_RETAINED_AGE
        internal var telemetryMaxEvaluationSummaries: Int = TelemetryPolicy.DEFAULT_MAX_EVALUATION_SUMMARIES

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

        /** Explicit telemetry base URL, for example `http://localhost:6555`. It wins over [domain]. */
        public fun telemetryUrl(url: String): Builder = apply { this.telemetryUrl = url }

        /** Send evaluation summaries (default true). */
        public fun collectEvaluationSummaries(enabled: Boolean): Builder = apply { this.collectEvaluationSummaries = enabled }

        /** Telemetry flush interval. Must be positive. */
        @JvmSynthetic
        public fun telemetryFlushInterval(interval: Duration): Builder =
            apply {
                require(interval.isPositive()) { "telemetryFlushInterval must be positive" }
                this.telemetryFlushInterval = interval
            }

        /** Telemetry flush interval in milliseconds (Java). Must be positive. */
        public fun telemetryFlushIntervalMillis(millis: Long): Builder = telemetryFlushInterval(millis.milliseconds)

        /** Overall deadline of one telemetry POST. Must be positive. */
        @JvmSynthetic
        public fun telemetryTimeout(timeout: Duration): Builder =
            apply {
                require(timeout.isPositive()) { "telemetryTimeout must be positive" }
                this.telemetryTimeout = timeout
            }

        /** Overall deadline of one telemetry POST in milliseconds (Java). Must be positive. */
        public fun telemetryTimeoutMillis(millis: Long): Builder = telemetryTimeout(millis.milliseconds)

        /** Retained-queue cap in batches. Must be positive. */
        public fun telemetryMaxRetainedBatches(batches: Int): Builder =
            apply {
                require(batches > 0) { "telemetryMaxRetainedBatches must be positive" }
                this.telemetryMaxRetainedBatches = batches
            }

        /** Retained-queue cap in bytes. Must be positive. */
        public fun telemetryMaxRetainedBytes(bytes: Int): Builder =
            apply {
                require(bytes > 0) { "telemetryMaxRetainedBytes must be positive" }
                this.telemetryMaxRetainedBytes = bytes
            }

        /** Max age of a retained batch. Must be positive. */
        @JvmSynthetic
        public fun telemetryMaxRetainedAge(age: Duration): Builder =
            apply {
                require(age.isPositive()) { "telemetryMaxRetainedAge must be positive" }
                this.telemetryMaxRetainedAge = age
            }

        /** Max age of a retained batch in milliseconds (Java). Must be positive. */
        public fun telemetryMaxRetainedAgeMillis(millis: Long): Builder = telemetryMaxRetainedAge(millis.milliseconds)

        /** Cap on distinct evaluation counters per window. Must be positive. */
        public fun telemetryMaxEvaluationSummaries(max: Int): Builder =
            apply {
                require(max > 0) { "telemetryMaxEvaluationSummaries must be positive" }
                this.telemetryMaxEvaluationSummaries = max
            }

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
