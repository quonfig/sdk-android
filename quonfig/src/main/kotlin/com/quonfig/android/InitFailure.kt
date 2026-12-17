package com.quonfig.android

import java.util.Locale
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// Startup-failure behaviour. Port of sdk-swift `InitFailure.swift`; spec
// project/plans/2026-10-05-init-failure-design.md sections A.2, B and C, and
// plan section 8.
//
// `initialize` waits up to `initTimeout` for the first config, retrying with
// jittered backoff. A cached copy on disk counts as config. When the timeout
// passes with no config at all (no network answer, no cache), the
// `onInitFailure` mode decides what happens.

/**
 * What `initialize` does when no config arrives within `initTimeout` and there
 * is no cached copy for this context.
 */
public enum class OnInitFailure {
    /**
     * Throw a [QuonfigInitException] (the default). A cached copy still counts
     * as config: with one on disk, `initialize` starts on it instead of throwing.
     */
    FAIL,

    /**
     * Keep waiting and retrying with no upper bound until a config arrives (or,
     * when a cached copy exists, start on it at the timeout).
     */
    WAIT,

    /**
     * Start anyway. With a cached copy, `initialize` returns at once on it;
     * without one, it returns at the timeout and getters serve the caller's
     * code defaults until a config arrives. Retries in the background.
     */
    CONTINUE,
    ;

    /** The spelling in log lines (`fail`, `wait`, `continue`), shared with every SDK. */
    internal val logName: String get() = name.lowercase(Locale.ROOT)
}

/** Where the values the client is serving right now came from. */
public enum class QuonfigConfigSource {
    /** A config fetched from Quonfig delivery in this process. */
    NETWORK,

    /** The last-known-good copy persisted on disk by an earlier run. */
    CACHE,

    /** No config: every getter returns the caller's code default. */
    DEFAULTS,
}

/** Why `initialize` failed under [OnInitFailure.FAIL] (sdk-swift `QuonfigInitError`). No client is returned. */
public sealed class QuonfigInitException(
    message: String,
) : Exception(message) {
    /** No SDK key was given. */
    public class MissingSdkKey : QuonfigInitException("no SDK key: pass a qf_pk_ key in QuonfigOptions")

    /** `initTimeout` passed and the last attempt hung (no leg failed fast) or none completed. */
    public class Timeout : QuonfigInitException("no config before initTimeout: the request to Quonfig delivery hung")

    /** `initTimeout` passed and the last attempt failed fast (refused, offline, an HTTP error). */
    public class Unavailable : QuonfigInitException("no config before initTimeout: Quonfig delivery could not be reached")

    /** Every API URL rejected the SDK key (401/403/404/410). */
    public class Unauthorized : QuonfigInitException("every API URL rejected the SDK key (check the key and environment)")
}

/** Retry cadence inside `initialize`: 0.5s, 1s, 2s, 4s, ... capped at 30s, each jittered by +/-20% (spec B.3). */
internal object InitRetry {
    val CAP: Duration = 30.seconds

    fun backoff(
        attempt: Int,
        random: Random = Random.Default,
    ): Duration {
        val exponent = (attempt - 1).coerceIn(0, 16).toDouble()
        val baseMs = min(CAP.inWholeMilliseconds.toDouble(), 500.0 * 2.0.pow(exponent))
        return min(CAP.inWholeMilliseconds.toDouble(), baseMs * random.nextDouble(0.8, 1.2)).milliseconds
    }
}

/** `5s`, `0.2s`, `none` for an unbounded timeout, or `0s` for a value `<= 0` (one attempt, decision D3). */
internal fun formatTimeoutSetting(t: Duration): String {
    if (t <= Duration.ZERO) return "0s"
    if (t.isInfinite()) return "none"
    val ms = t.inWholeMilliseconds
    return if (ms % 1000 == 0L) "${ms / 1000}s" else "${ms / 1000.0}s"
}

/** Seconds with one decimal (`5.0s`), or `XmYs` from one minute up. */
internal fun formatElapsed(ms: Long): String {
    val t = ms.coerceAtLeast(0)
    if (t < 60_000) return String.format(Locale.ROOT, "%.1fs", t / 1000.0)
    val total = t / 1000
    return "${total / 60}m${total % 60}s"
}

/**
 * Where the served values came from, plus the "init ended without a network
 * config" state that drives the background retry WARN and the one recovery
 * line (spec C). [now] is a monotonic clock in milliseconds.
 */
internal class InitState(
    private val now: () -> Long,
    private val log: QuonfigLogSink,
) {
    private val lock = Any()
    private var currentSource = QuonfigConfigSource.DEFAULTS
    private var degraded = false
    private var lastBackgroundLog: Long? = null
    val startedAt: Long = now()

    val source: QuonfigConfigSource get() = synchronized(lock) { currentSource }

    val isDegraded: Boolean get() = synchronized(lock) { degraded }

    fun setSource(source: QuonfigConfigSource) {
        synchronized(lock) { currentSource = source }
    }

    /**
     * Init returned without a network config: log the heal when one lands. A
     * no-op once a network config is served (an attempt still in flight at the
     * deadline can land before init gets here).
     */
    fun markDegraded() {
        synchronized(lock) {
            if (currentSource != QuonfigConfigSource.NETWORK) degraded = true
        }
    }

    /** A current-context network result was applied. */
    fun networkApplied(version: String) {
        val wasDegraded =
            synchronized(lock) {
                val was = degraded
                degraded = false
                currentSource = QuonfigConfigSource.NETWORK
                lastBackgroundLog = null
                was
            }
        if (!wasDegraded) return
        val versionPart = if (version.isEmpty()) "" else " (version $version)"
        emitSafely(
            log,
            QuonfigLogLevel.INFO,
            "[quonfig] init recovered: config loaded after ${formatElapsed(now() - startedAt)}$versionPart. Now serving live config.",
        )
    }

    /**
     * A background fetch failed. While degraded, logs a WARN every 30s for the
     * first 5 minutes after start, then every 5 minutes.
     */
    fun backgroundFailure(summary: String?) {
        val line =
            synchronized(lock) {
                if (!degraded) return
                val t = now()
                val sinceStart = t - startedAt
                val interval = if (sinceStart < 300_000) 30_000L else 300_000L
                val last = lastBackgroundLog
                if (last != null && t - last < interval) return
                lastBackgroundLog = t
                val serving = if (currentSource == QuonfigConfigSource.CACHE) "cache" else "defaults"
                "[quonfig] still not connected to Quonfig delivery (${formatElapsed(sinceStart)} since start);" +
                    " serving $serving. ${summary ?: "no response"}"
            }
        emitSafely(log, QuonfigLogLevel.WARN, line)
    }
}

/** How the init wait ended. */
internal sealed class InitOutcome {
    object Loaded : InitOutcome()

    /** `initTimeout` passed (or the one attempt of `initTimeout <= 0` ended). [hung]: the last attempt hung or none completed. */
    data class TimedOut(
        val hung: Boolean,
    ) : InitOutcome()

    /** Every API URL rejected the SDK key (401/403/404/410). */
    data class Unauthorized(
        val status: Int,
        val host: String,
    ) : InitOutcome()
}

/** Emits [message], ignoring a sink that throws: logging must never break the SDK. */
internal fun emitSafely(
    sink: QuonfigLogSink,
    level: QuonfigLogLevel,
    message: String,
) {
    try {
        sink.emit(level, message)
    } catch (e: Exception) {
        // A failing sink must not break init or polling.
    }
}
