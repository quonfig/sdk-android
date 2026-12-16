package com.quonfig.sdk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The Quonfig client. Port of sdk-swift `Quonfig.swift`.
 *
 * Init is fail-by-default (plan section 8): it waits up to `initTimeout` for
 * the first config, retrying with jittered backoff. A cached copy counts as
 * config. With neither, [OnInitFailure] decides: `FAIL` throws a
 * [QuonfigInitException] and returns no client, `WAIT` keeps waiting, and
 * `CONTINUE` returns a client serving code defaults that heals in the
 * background. Getters are synchronous, never block and never throw.
 *
 * The public `initialize` entry point (it needs an Android `Context` for the
 * disk cache and lifecycle) arrives with those providers; until then the
 * client is assembled through the internal `make` seam.
 */
public class Quonfig internal constructor(
    private val options: QuonfigOptions,
    private val loader: Loader,
    private val store: Store,
    private val persistence: PersistenceStore?,
    private val fingerprintFn: ContextFingerprintFn,
    private val initState: InitState,
    private val scope: CoroutineScope,
    pollScheduler: PollScheduler?,
    authProbeDelay: () -> Duration,
    private val log: QuonfigLogSink,
    private val ioContext: CoroutineContext,
) {
    private val envKey: String = envKey(options)
    private val isShutdown = AtomicBoolean(false)

    /** The poll loop. Its fetch applies a result only for the current context and logs degraded retries. */
    internal val poller: Poller =
        Poller(
            fetch = ::backgroundFetch,
            scheduler = pollScheduler ?: CoroutinePollScheduler(scope),
            logSink = options.logSink,
            authProbeDelay = authProbeDelay,
        )

    /** True once any envelope (network or cache) has been applied. False while a `CONTINUE` client serves code defaults. */
    public val isReady: Boolean get() = store.isReady

    /** Where the values served right now came from. */
    public val source: QuonfigConfigSource get() = initState.source

    /** The context the client evaluates for. */
    public val context: QuonfigContext get() = loader.context

    /** Suspend until [isReady]. Returns at once when it already is; cancellable. */
    @JvmSynthetic
    public suspend fun waitForReady() {
        if (store.isReady) return
        suspendCancellableCoroutine { cont ->
            val id = store.addReadyWaiter { cont.resume(Unit) }
            if (id != null) cont.invokeOnCancellation { store.removeReadyWaiter(id) }
        }
    }

    // Getters: synchronous, never block, never throw. A missing key, wrong type
    // or not-ready client returns the default (getter contract qfg-zvyy).

    /** True only for a stored bool `true`. */
    @JvmOverloads
    public fun isEnabled(
        key: String,
        logExposure: Boolean = true,
    ): Boolean = store.isEnabled(key, logExposure)

    /** String value, or [default]. */
    @JvmOverloads
    public fun string(
        key: String,
        default: String,
        logExposure: Boolean = true,
    ): String = store.string(key, default, logExposure)

    /** Int value (64-bit), or [default]. Java sees `getInt`. */
    @JvmName("getInt")
    @JvmOverloads
    public fun int(
        key: String,
        default: Long,
        logExposure: Boolean = true,
    ): Long = store.int(key, default, logExposure)

    /** Double value, or [default]. Java sees `getDouble`. */
    @JvmName("getDouble")
    @JvmOverloads
    public fun double(
        key: String,
        default: Double,
        logExposure: Boolean = true,
    ): Double = store.double(key, default, logExposure)

    /** String-list value, or [default]. */
    @JvmOverloads
    public fun stringList(
        key: String,
        default: List<String>,
        logExposure: Boolean = true,
    ): List<String> = store.stringList(key, default, logExposure)

    /** Duration value, or [default]. Java callers use [durationMillis]. */
    @JvmSynthetic
    public fun duration(
        key: String,
        default: Duration,
        logExposure: Boolean = true,
    ): Duration = store.duration(key, default, logExposure)

    /** Duration value in milliseconds, or [defaultMillis]. */
    @JvmOverloads
    public fun durationMillis(
        key: String,
        defaultMillis: Long,
        logExposure: Boolean = true,
    ): Long = store.durationMillis(key, defaultMillis, logExposure)

    /** A json config as `Map<String, Any?>`, `List<Any?>` or a scalar, or null. */
    public fun json(key: String): Any? = store.json(key)

    /** Evaluation details with the value read as its own config type. */
    public fun details(key: String): EvaluationDetails = store.details(key)

    /** Evaluation details with the value read as [asType]. */
    public fun details(
        key: String,
        asType: QuonfigValueType,
    ): EvaluationDetails = store.details(key, asType)

    /**
     * Stop polling and cancel every background task (init retries, the
     * `CONTINUE` confirm fetch). Idempotent. Getters keep serving the last values.
     */
    @JvmSynthetic
    public suspend fun shutdown() {
        if (!isShutdown.compareAndSet(false, true)) return
        poller.stop()
        scope.coroutineContext[Job]?.cancelAndJoin()
    }

    /** [shutdown] without waiting, for a failed or cancelled init (the caller may already be cancelled). */
    private fun abandon() {
        isShutdown.set(true)
        poller.stop()
        scope.coroutineContext[Job]?.cancel()
    }

    /** The poll the lifecycle would fire (tests). */
    internal suspend fun refreshForTesting() {
        poller.refreshNow()
    }

    /** One poll-loop fetch. A failure while degraded logs the throttled WARN, then reaches the poller. */
    private suspend fun backgroundFetch() {
        try {
            fetchApplyPersist()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            initState.backgroundFailure(loader.lastFailureSummary)
            throw e
        }
    }

    /**
     * Fetch for the loader's current context, then apply and persist the result
     * only while that context is still current (sdk-swift `fetchApplyPersist`).
     * Returns false for a discarded result. A current-context result is
     * persisted even when the generation guard refuses it; the store's
     * watermark keeps the disk copy from moving backwards.
     */
    private suspend fun fetchApplyPersist(): Boolean {
        val (ctx, result) = loader.loadForCurrentContext()
        // Shut down (or cancelled) while the request was in flight: land nothing.
        currentCoroutineContext().ensureActive()
        if (isShutdown.get()) return false
        val fp = fingerprintFn.fingerprint(ctx)
        if (!store.applyIfCurrent(result.envelope, fp)) return false
        initState.networkApplied(result.envelope.meta.version)
        try {
            persistence?.let { p -> withContext(ioContext) { p.save(result.envelope, envKey, fp) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emitSafely(log, QuonfigLogLevel.WARN, "[quonfig] could not save the config cache: ${e.javaClass.simpleName}")
        }
        return true
    }

    /**
     * Wait for the first config and apply [mode] (spec B.3, logs per spec C).
     * Returns when the client should be handed to the caller; throws
     * [QuonfigInitException] under `FAIL` with no config at all.
     */
    private suspend fun awaitFirstConfig(
        mode: OnInitFailure,
        hasCache: Boolean,
        timeout: Duration,
        backoff: (Int) -> Duration,
        now: () -> Long,
    ) {
        val timeoutText = formatTimeoutSetting(timeout)
        emitSafely(log, QuonfigLogLevel.DEBUG, "[quonfig] init: fetching config (initTimeout=$timeoutText, onInitFailure=${mode.logName})")

        // CONTINUE with a cached copy returns at once on it; one background fetch confirms it.
        if (mode == OnInitFailure.CONTINUE && hasCache) {
            scope.launch {
                try {
                    fetchApplyPersist()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    initState.markDegraded()
                    emitSafely(
                        log,
                        QuonfigLogLevel.WARN,
                        "[quonfig] init: config not loaded. onInitFailure=continue: serving cached config." +
                            " Retrying in background. ${loader.lastFailureSummary ?: "no response"}",
                    )
                }
            }
            return
        }

        val outcome = CompletableDeferred<InitOutcome>()
        val pastTimeout = AtomicBoolean(false)
        val start = now()
        // initTimeout <= 0 has no timer: exactly one attempt, then the policy (D3).
        val oneAttempt = timeout <= Duration.ZERO

        // The deadline: WAIT with no cache keeps going; everything else ends the
        // wait. The reason is the LAST attempt's (D2): timeout when it hung (no
        // leg failed fast, including an attempt still in flight), else unavailable.
        suspend fun deadline() {
            pastTimeout.set(true)
            if (mode == OnInitFailure.WAIT && !hasCache) {
                emitSafely(
                    log,
                    QuonfigLogLevel.WARN,
                    "[quonfig] init: no config after ${formatElapsed(now() - start)}." +
                        " onInitFailure=wait: still blocking startup and retrying indefinitely." +
                        " ${loader.lastFailureSummary ?: "no response"}. Use onInitFailure=fail or continue to bound startup.",
                )
                return
            }
            outcome.complete(InitOutcome.TimedOut(hung = !loader.cycleHadFastFailure))
        }

        // Retries until a config lands, every leg rejects the key (except WAIT
        // with no cache), or the deadline ends the wait. An attempt in flight when
        // the wait ends is not cancelled (except on a FAIL throw or shutdown): it
        // lands through the same context check as a poll.
        val attempts =
            scope.launch {
                var attempt = 0
                var loggedFirstFailure = false
                var loggedAuth = false
                var lastProgress = start
                while (!outcome.isCompleted) {
                    attempt++
                    try {
                        fetchApplyPersist()
                        outcome.complete(InitOutcome.Loaded)
                        return@launch
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: AuthRejectedException) {
                        // Only every leg rejecting is unauthorized (D1); a primary-only
                        // rejection is an ordinary failed attempt.
                        if (e.everyLegRejected) {
                            if (mode != OnInitFailure.WAIT || hasCache) {
                                outcome.complete(InitOutcome.Unauthorized(e.status, e.host))
                                return@launch
                            }
                            if (!loggedAuth) {
                                loggedAuth = true
                                emitSafely(
                                    log,
                                    QuonfigLogLevel.WARN,
                                    "[quonfig] init: SDK key rejected (${e.status}) by ${e.host}." +
                                        " Check the key and environment. onInitFailure=wait: retrying.",
                                )
                            }
                        }
                    } catch (e: Exception) {
                        // A failed attempt: retry after the backoff.
                    }
                    if (outcome.isCompleted) return@launch
                    if (oneAttempt && attempt == 1) {
                        deadline()
                        if (outcome.isCompleted) return@launch
                    }

                    val errs = loader.lastFailureSummary ?: "no response"
                    val t = now()
                    if (!loggedFirstFailure && !oneAttempt) {
                        loggedFirstFailure = true
                        lastProgress = t
                        emitSafely(
                            log,
                            QuonfigLogLevel.WARN,
                            "[quonfig] init: config not loaded yet, retrying until initTimeout ($timeoutText). $errs",
                        )
                    } else if (pastTimeout.get()) {
                        if (t - lastProgress >= 30_000) {
                            lastProgress = t
                            emitSafely(
                                log,
                                QuonfigLogLevel.WARN,
                                "[quonfig] init: still blocked waiting for config (${formatElapsed(
                                    t - start,
                                )} elapsed, attempt $attempt). $errs",
                            )
                        }
                    } else if (t - lastProgress >= 5_000) {
                        lastProgress = t
                        emitSafely(
                            log,
                            QuonfigLogLevel.WARN,
                            "[quonfig] init: still waiting for config (${formatElapsed(t - start)} elapsed of $timeoutText," +
                                " attempt $attempt). $errs",
                        )
                    }
                    delay(backoff(attempt))
                }
            }

        // Resume on whichever of outcome or timeout comes first: never join the
        // attempt, so a hung fetch cannot hold init past initTimeout.
        val timer =
            if (!oneAttempt && timeout.isFinite()) {
                scope.launch {
                    delay(timeout)
                    deadline()
                }
            } else {
                null
            }
        val result =
            try {
                outcome.await()
            } finally {
                timer?.cancel()
            }
        if (result == InitOutcome.Loaded) return

        val elapsed = formatElapsed(now() - start)
        val errs = loader.lastFailureSummary ?: "no response"
        val why =
            if (result is InitOutcome.Unauthorized) {
                "SDK key rejected (${result.status}) by ${result.host}"
            } else {
                "no config after $elapsed"
            }

        if (hasCache) {
            // A cached copy counts as config, in every mode.
            initState.markDegraded()
            emitSafely(
                log,
                QuonfigLogLevel.WARN,
                "[quonfig] init: $why. onInitFailure=${mode.logName}: STARTING ON cached config" +
                    " (a cached copy counts as config). Retrying in background. $errs",
            )
            return
        }

        if (mode == OnInitFailure.FAIL) {
            attempts.cancel()
            val error: QuonfigInitException
            if (result is InitOutcome.Unauthorized) {
                error = QuonfigInitException.Unauthorized()
                emitSafely(
                    log,
                    QuonfigLogLevel.ERROR,
                    "[quonfig] init FAILED: SDK key rejected (${result.status}) by ${result.host}." +
                        " Check the key and environment. onInitFailure=fail: raising now.",
                )
            } else {
                val hung = (result as InitOutcome.TimedOut).hung
                error = if (hung) QuonfigInitException.Timeout() else QuonfigInitException.Unavailable()
                emitSafely(
                    log,
                    QuonfigLogLevel.ERROR,
                    "[quonfig] init FAILED: no config after $elapsed. $errs." +
                        " onInitFailure=fail: raising QuonfigInitException. Options: onInitFailure=wait to keep" +
                        " waiting, onInitFailure=continue to start on code defaults, or raise initTimeout.",
                )
            }
            throw error
        }

        // WAIT with no cache only ends on Loaded, so this is CONTINUE (a client SDK logs it at WARN, spec C).
        initState.markDegraded()
        emitSafely(
            log,
            QuonfigLogLevel.WARN,
            "[quonfig] init: $why. onInitFailure=continue: STARTING ON CODE DEFAULTS." +
                " This instance may disagree with the rest of your fleet. Retrying in background. $errs",
        )
    }

    internal companion object {
        val DEFAULT_INIT_TIMEOUT: Duration = 5.seconds

        /** A per-(key, domain) cache namespace, hashed so the SDK key never lands on disk in clear text. */
        fun envKey(options: QuonfigOptions): String = sha256Hex("${options.sdkKey}|${options.domain}".toByteArray(Charsets.UTF_8))

        /**
         * The injectable assembly seam (sdk-swift `make`): builds the client from
         * a prebuilt [loader] and [persistence], runs the init state machine
         * (plan section 8), then starts polling at `options.pollInterval`.
         * [now] is a monotonic clock in milliseconds. The client's coroutines run
         * on [coroutineContext] under a child supervisor job.
         */
        suspend fun make(
            options: QuonfigOptions,
            context: QuonfigContext,
            loader: Loader,
            persistence: PersistenceStore?,
            onInitFailure: OnInitFailure = OnInitFailure.FAIL,
            initTimeout: Duration = DEFAULT_INIT_TIMEOUT,
            fingerprint: ContextFingerprintFn = ContextFingerprintFn.DEFAULT,
            pollScheduler: PollScheduler? = null,
            authProbeDelay: () -> Duration = { Poller.randomAuthProbeDelay() },
            initRetryBackoff: (Int) -> Duration = { InitRetry.backoff(it) },
            now: () -> Long = { System.nanoTime() / 1_000_000 },
            coroutineContext: CoroutineContext = Dispatchers.Default,
            ioContext: CoroutineContext = Dispatchers.IO,
        ): Quonfig {
            if (options.sdkKey.isBlank()) throw QuonfigInitException.MissingSdkKey()
            val log = options.logSink ?: AndroidLogSink
            val store = Store(options.logSink)
            val initState = InitState(now, log)

            // An explicit one-entry apiUrls drops the secondary (sdk-swift, sdk-go).
            val explicit = options.apiUrls
            if (explicit != null && explicit.size < 2) {
                emitSafely(
                    log,
                    QuonfigLogLevel.WARN,
                    "[quonfig] explicit apiURLs disables automatic failover to the secondary;" +
                        " pass both primary and secondary URLs to keep it",
                )
            }

            val envKey = envKey(options)
            val fp = fingerprint.fingerprint(context)
            store.setContextTag(fp)

            // Cold start: serve the cached envelope for this context before the network answers.
            val cached =
                persistence?.let { p ->
                    try {
                        withContext(ioContext) { p.load(envKey, fp) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        emitSafely(log, QuonfigLogLevel.WARN, "[quonfig] could not read the config cache: ${e.javaClass.simpleName}")
                        null
                    }
                }
            if (cached != null) {
                store.apply(cached)
                initState.setSource(QuonfigConfigSource.CACHE)
            }

            // Created after the cache read, so a caller cancelled during it leaves no child job behind.
            val handler =
                CoroutineExceptionHandler { _, e ->
                    emitSafely(log, QuonfigLogLevel.ERROR, "[quonfig] internal error: ${e.javaClass.simpleName}")
                }
            val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]) + handler)
            val client =
                Quonfig(options, loader, store, persistence, fingerprint, initState, scope, pollScheduler, authProbeDelay, log, ioContext)
            try {
                client.awaitFirstConfig(onInitFailure, cached != null, initTimeout, initRetryBackoff, now)
            } catch (e: Throwable) {
                // A FAIL throw or a cancelled WAIT: no client is returned, so nothing keeps running.
                client.abandon()
                throw e
            }
            // Foreground at launch until the lifecycle provider (plan section 9) drives start/stop.
            client.poller.start(options.pollInterval)
            return client
        }
    }
}
