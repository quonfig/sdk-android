package com.quonfig.sdk

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Client options (sdk-swift `Configuration`). Build with [Builder]; Java callers
 * use the `*Millis` setters, because `kotlin.time.Duration` is a value class
 * Java cannot construct.
 *
 * This holds the options init and polling read today. The transport,
 * telemetry and cache options from plan section 6 join it with the PRs that
 * use them.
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

    /** Fluent builder. */
    public class Builder(
        internal val sdkKey: String,
    ) {
        internal var domain: String = DEFAULT_DOMAIN
        internal var apiUrls: List<String>? = null
        internal var pollInterval: Duration = DEFAULT_POLL_INTERVAL
        internal var logSink: QuonfigLogSink? = null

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

        /** The options. */
        public fun build(): QuonfigOptions = QuonfigOptions(this)
    }

    internal companion object {
        val DEFAULT_POLL_INTERVAL: Duration = 60.seconds
    }
}
