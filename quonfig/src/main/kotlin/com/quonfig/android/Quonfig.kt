package com.quonfig.android

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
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
 * Callbacks (change listeners and the `*Async` twins of the suspend
 * functions) run on the main thread, in order.
 *
 * Create one with [initialize] (Kotlin) or [initializeAsync] (Java). The
 * last-known-good cache and the telemetry queue live under the app's
 * `noBackupFilesDir`; polling pauses while the app is in the background.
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
    private val callbackExecutor: Executor,
    dispatcher: CoroutineContext,
    private val telemetry: TelemetryReporter?,
) {
    /** Foreground/background handling; null without a lifecycle provider (tests, a secondary process). */
    @Volatile private var lifecycle: LifecycleCoordinator? = null

    private val envKey: String = envKey(options)
    private val isShutdown = AtomicBoolean(false)

    /**
     * Runs the `*Async` twins. Not a child of [scope], so a call made after
     * shutdown still reports its error to the callback.
     */
    private val asyncScope = CoroutineScope(dispatcher.minusKey(Job) + SupervisorJob())

    /** Serializes the in-memory half of [updateContext]; never held across a fetch. */
    private val contextSwitchLock = Mutex()
    private val switchLock = Any()

    /** Bumped by every switch before the loader moves; a fetch completes a switch only if it began at or after it. */
    private val switchSeq = AtomicLong()

    /** The latest [updateContext] still waiting for its fetch. Guarded by [switchLock]. */
    private var pendingSwitch: PendingSwitch? = null

    private class PendingSwitch(
        val fingerprint: String,
        val seq: Long,
        val done: CompletableDeferred<Unit>,
    )

    private val changeCounter = MutableStateFlow(0L)

    init {
        // Bumped on the installing thread, before listeners are posted.
        store.subscribe { changeCounter.update { it + 1 } }
        // Each exposed read of a present key is one telemetry count (never blocks the read).
        if (telemetry != null) store.exposureRecorder = telemetry::record
    }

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

    /** [waitForReady] for Java: [callback] runs on the main thread once ready (at once when it already is). */
    public fun waitForReadyAsync(callback: QuonfigReadyCallback): QuonfigCancellable {
        val cancelled = AtomicBoolean(false)
        val id =
            store.addReadyWaiter {
                post { if (!cancelled.get()) callback.onReady() }
            }
        return QuonfigCancellable {
            cancelled.set(true)
            if (id != null) store.removeReadyWaiter(id)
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

    // Observation

    /**
     * Call [listener] after each change to the resolved config (change-only: a
     * poll that returns the same values does not call it). Runs on the main
     * thread. Close the result to unsubscribe.
     */
    public fun subscribe(listener: QuonfigChangeListener): QuonfigSubscription {
        // Checked again on the main thread: a change posted before close() is not delivered.
        val closed = AtomicBoolean(false)
        val registration = store.subscribe { post { if (!closed.get()) listener.onChange() } }
        return QuonfigSubscription {
            closed.set(true)
            registration.close()
        }
    }

    /**
     * A counter that goes up once per applied change. In Compose:
     * `val version by quonfig.changes.collectAsState()`, then read the getters
     * keyed on `version`.
     */
    public val changes: StateFlow<Long> = changeCounter.asStateFlow()

    // Context

    /**
     * Switch to [context]. The previous context's values stop being served at
     * once: the client serves the new context's cached copy, or the caller's
     * defaults when there is none, then refetches.
     *
     * Returns once the new context's fetch has applied or failed (a failure
     * keeps the cache or defaults and does not throw). A fetch for the old
     * context still in flight is cancelled and never served or persisted. A
     * call that a later switch supersedes returns as soon as that switch
     * replaces it. Same-context calls refetch too.
     *
     * @throws IllegalStateException when the client is shut down, before or during the call.
     */
    @JvmSynthetic
    public suspend fun updateContext(context: QuonfigContext) {
        checkNotShutdown()
        val fp = fingerprintFn.fingerprint(context)
        // NonCancellable: a caller cancelled halfway must not leave the loader on
        // one context and the store tagged with another.
        val (pending, generation) =
            withContext(NonCancellable) {
                contextSwitchLock.withLock {
                    checkNotShutdown()
                    val pending = beginSwitch(fp)
                    loader.context = context
                    val cached = loadCached(fp)
                    if (store.resetForContextSwitch(cached, fp)) {
                        initState.setSource(if (cached == null) QuonfigConfigSource.DEFAULTS else QuonfigConfigSource.CACHE)
                    }
                    pending to poller.beginContextSwitch()
                }
            }
        // The fetch runs in the client's scope, so a superseded caller is not
        // held by a later context's fetch. If the generation moved on before it
        // started (a poller restart or auth-failed rearm) and this switch is still
        // waiting, fetch under the current generation rather than wait for a later poll.
        scope.launch {
            var gen = generation
            while (!poller.fetchForGeneration(gen) && isPending(pending)) gen = poller.currentGeneration
        }
        pending.done.await()
    }

    /** [updateContext] for Java. [callback] runs on the main thread; cancelling skips it (the switch itself still happens). */
    public fun updateContextAsync(
        context: QuonfigContext,
        callback: QuonfigCompletionCallback,
    ): QuonfigCancellable = launchAsync(callback, CoroutineStart.ATOMIC) { updateContext(context) }

    // Logging gate

    /**
     * The threshold the `log_level` config at [loggerKey] resolves to, or null
     * when it is absent, not loaded yet, or holds an unknown level. Records no exposure.
     */
    public fun logLevelThreshold(loggerKey: String): QuonfigLogLevel? {
        val d = store.details(loggerKey)
        if (d.reason == EvaluationReason.ERROR) return null
        val raw = (d.value as? QuonfigValue.Str)?.value ?: return null
        return QuonfigLogLevel.fromWire(raw)
    }

    /**
     * Whether a record at [level] passes the `log_level` config at [loggerKey]
     * (sdk-go `ShouldLog`): true when [level] is at or above the threshold, and
     * true when no threshold resolves.
     */
    public fun shouldLog(
        level: QuonfigLogLevel,
        loggerKey: String,
    ): Boolean {
        val threshold = logLevelThreshold(loggerKey) ?: return true
        return level >= threshold
    }

    // Teardown

    /**
     * Send the evaluation summaries recorded so far, now, instead of at the
     * next tick. Respects the telemetry transport rules: nothing is sent while
     * a POST is in flight or within 30s of a failed one (the window waits for
     * the next tick). Never throws for a telemetry failure. A no-op when
     * telemetry is off or the client is shut down.
     */
    @JvmSynthetic
    public suspend fun flush() {
        val t = telemetry ?: return
        if (isShutdown.get()) return
        withContext(ioContext) { t.tick() }
    }

    /** [flush] for Java. [callback], if given, runs on the main thread once done. */
    @JvmOverloads
    public fun flushAsync(callback: QuonfigCompletionCallback? = null) {
        launchAsync(callback) { flush() }
    }

    /**
     * Stop polling and cancel every background task (init retries, the
     * `CONTINUE` confirm fetch). An [updateContext] still waiting throws
     * [IllegalStateException]. Idempotent. Getters keep serving the last values.
     *
     * The telemetry loop stops, and the live window gets one final POST of at
     * most 5s; it is written to disk first, so a failed POST is sent on the
     * next start. Batches retained from earlier failures are not sent here.
     */
    @JvmSynthetic
    public suspend fun shutdown() {
        if (!isShutdown.compareAndSet(false, true)) return
        lifecycle?.stop()
        poller.stop()
        failPendingSwitch()
        telemetry?.let { t ->
            withContext(NonCancellable) {
                t.stop()
                withContext(ioContext) { t.finalFlush() }
            }
        }
        scope.coroutineContext[Job]?.cancelAndJoin()
    }

    /** [shutdown] for Java. [callback], if given, runs on the main thread once stopped. */
    @JvmOverloads
    public fun shutdownAsync(callback: QuonfigCompletionCallback? = null) {
        launchAsync(callback) { shutdown() }
    }

    /** [shutdown] without waiting, for a failed or cancelled init (the caller may already be cancelled). */
    private fun abandon() {
        isShutdown.set(true)
        poller.stop()
        failPendingSwitch()
        scope.coroutineContext[Job]?.cancel()
    }

    private fun checkNotShutdown() {
        check(!isShutdown.get()) { "the Quonfig client is shut down" }
    }

    /** Record a new switch to [fp], releasing the one it supersedes. */
    private fun beginSwitch(fp: String): PendingSwitch {
        val next = PendingSwitch(fp, switchSeq.incrementAndGet(), CompletableDeferred())
        val superseded =
            synchronized(switchLock) {
                pendingSwitch.also { pendingSwitch = next }
            }
        superseded?.done?.complete(Unit)
        // A shutdown that ran before this switch registered could not fail it.
        if (isShutdown.get()) failPendingSwitch()
        return next
    }

    /** A fetch for [fp] that began at switch [seq] applied or failed: release a switch it answers. */
    private fun settleSwitch(
        fp: String,
        seq: Long,
    ) {
        val done =
            synchronized(switchLock) {
                val p = pendingSwitch
                if (p == null || p.fingerprint != fp || seq < p.seq) return
                pendingSwitch = null
                p.done
            }
        done.complete(Unit)
    }

    private fun isPending(p: PendingSwitch): Boolean = synchronized(switchLock) { pendingSwitch === p }

    private fun failPendingSwitch() {
        val p = synchronized(switchLock) { pendingSwitch.also { pendingSwitch = null } }
        p?.done?.completeExceptionally(IllegalStateException("the Quonfig client was shut down"))
    }

    /** This context's cached envelope, or null (a read error is logged, never thrown). */
    private suspend fun loadCached(fp: String): EvalEnvelope? {
        val p = persistence ?: return null
        return try {
            withContext(ioContext) { p.load(envKey, fp) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emitSafely(log, QuonfigLogLevel.WARN, "[quonfig] could not read the config cache: ${e.javaClass.simpleName}")
            null
        }
    }

    /** Runs [cb] through the callback executor, logging (class name only) anything it throws. */
    private fun post(cb: () -> Unit) {
        try {
            callbackExecutor.execute {
                try {
                    cb()
                } catch (e: VirtualMachineError) {
                    throw e
                } catch (e: Throwable) {
                    emitSafely(log, QuonfigLogLevel.WARN, "[quonfig] a callback threw ${e.javaClass.name}")
                }
            }
        } catch (e: Exception) {
            emitSafely(log, QuonfigLogLevel.WARN, "[quonfig] could not post a callback: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Runs [block] for a Java twin; reports its outcome to [callback] on the main
     * thread unless cancelled (checked again on the main thread). [start] ATOMIC
     * makes a block that is cancelled before it starts still run to its first suspension.
     */
    private fun launchAsync(
        callback: QuonfigCompletionCallback?,
        start: CoroutineStart = CoroutineStart.DEFAULT,
        block: suspend () -> Unit,
    ): QuonfigCancellable {
        val cancelled = AtomicBoolean(false)
        val job =
            asyncScope.launch(start = start) {
                val error =
                    try {
                        block()
                        null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e
                    }
                if (callback != null) post { if (!cancelled.get()) callback.onComplete(error) }
            }
        return QuonfigCancellable {
            cancelled.set(true)
            job.cancel()
        }
    }

    /** The store (tests). */
    internal val storeForTesting: Store get() = store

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
        // Context before switch sequence: a switch bumps the sequence before it
        // moves the loader, so a fetch that sees the new context also sees its sequence.
        val ctx = loader.context
        val seq = switchSeq.get()
        val fp = fingerprintFn.fingerprint(ctx)
        val result =
            try {
                loader.loadFor(ctx).result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed fetch ends an updateContext wait too: it keeps the cache or defaults.
                settleSwitch(fp, seq)
                throw e
            }
        // Shut down (or cancelled) while the request was in flight: land nothing.
        currentCoroutineContext().ensureActive()
        if (isShutdown.get()) return false
        if (!store.applyIfCurrent(result.envelope, fp)) return false
        initState.networkApplied(result.envelope.meta.version)
        try {
            persistence?.let { p -> withContext(ioContext) { p.save(result.envelope, envKey, fp) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emitSafely(log, QuonfigLogLevel.WARN, "[quonfig] could not save the config cache: ${e.javaClass.simpleName}")
        }
        settleSwitch(fp, seq)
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

    public companion object {
        internal val DEFAULT_INIT_TIMEOUT: Duration = 5.seconds

        /**
         * Create a client and wait for its first config (plan section 8).
         *
         * [context] may be any Context; the application context is taken from
         * it. The key comes from [options] when given, else [sdkKey]. Under
         * the default [OnInitFailure.FAIL], no config within [initTimeout] (and
         * no cached copy) throws [QuonfigInitException] and returns no client.
         * Never waits on the main thread, but do not `runBlocking` it there:
         * launch it from a coroutine (for example
         * `ProcessLifecycleOwner.get().lifecycleScope`).
         *
         * Initialize in one process only. In a secondary process (`:sync`)
         * the client works but does not follow the app lifecycle.
         */
        @JvmSynthetic
        public suspend fun initialize(
            context: Context,
            sdkKey: String? = null,
            quonfigContext: QuonfigContext,
            options: QuonfigOptions? = null,
            onInitFailure: OnInitFailure = OnInitFailure.FAIL,
            initTimeout: Duration = DEFAULT_INIT_TIMEOUT,
            fingerprint: ContextFingerprintFn = ContextFingerprintFn.DEFAULT,
        ): Quonfig {
            val opts = options ?: QuonfigOptions.Builder(sdkKey ?: "").build()
            if (opts.sdkKey.isBlank()) throw QuonfigInitException.MissingSdkKey()
            val log = opts.logSink ?: AndroidLogSink
            val app = context.applicationContext ?: context
            val (baseDir, processName) = withContext(Dispatchers.IO) { app.noBackupFilesDir to ProcessInfo.currentName() }
            val main = ProcessInfo.isMainProcess(app, processName)
            if (!main) {
                emitSafely(
                    log,
                    QuonfigLogLevel.INFO,
                    "[quonfig] running outside the app's main process: the client does not follow the app" +
                        " lifecycle here (polling runs continuously). Initialize Quonfig in one process.",
                )
            }
            return make(
                options = opts,
                context = quonfigContext,
                loader = loaderFor(opts, quonfigContext),
                persistence = FilePersistenceStore(baseDir, opts.logSink),
                onInitFailure = onInitFailure,
                initTimeout = initTimeout,
                fingerprint = fingerprint,
                telemetry =
                    TelemetryReporter.create(
                        opts,
                        baseDir,
                        opts.logSink,
                        TelemetryReporter.processTag(
                            processName ?: app.packageName,
                        ),
                    ),
                lifecycle = if (main) ProcessLifecycleProvider() else null,
            )
        }

        /**
         * [initialize] for Java. [callback] runs on the main thread with the
         * client, or with the [QuonfigInitException]. Cancelling skips the
         * callback (a client created after the cancel is shut down) and ends a
         * [OnInitFailure.WAIT] init.
         */
        @JvmStatic
        @JvmOverloads
        public fun initializeAsync(
            context: Context,
            options: QuonfigOptions,
            quonfigContext: QuonfigContext,
            callback: QuonfigInitCallback,
            onInitFailure: OnInitFailure = OnInitFailure.FAIL,
            initTimeoutMillis: Long = DEFAULT_INIT_TIMEOUT.inWholeMilliseconds,
        ): QuonfigCancellable {
            val cancelled = AtomicBoolean(false)
            val log = options.logSink ?: AndroidLogSink
            val job =
                CoroutineScope(Dispatchers.Default + SupervisorJob()).launch {
                    val (client, error) =
                        try {
                            initialize(
                                context,
                                quonfigContext = quonfigContext,
                                options = options,
                                onInitFailure = onInitFailure,
                                initTimeout = initTimeoutMillis.milliseconds,
                            ) to null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: QuonfigInitException) {
                            null to e
                        } catch (e: Exception) {
                            emitSafely(log, QuonfigLogLevel.ERROR, "[quonfig] init failed unexpectedly: ${e.javaClass.simpleName}")
                            null to (QuonfigInitException.Unavailable().apply { initCause(e) })
                        }
                    MainThreadExecutor.execute {
                        if (cancelled.get()) {
                            client?.shutdownAsync()
                        } else {
                            try {
                                callback.onResult(client, error)
                            } catch (e: VirtualMachineError) {
                                throw e
                            } catch (e: Throwable) {
                                emitSafely(log, QuonfigLogLevel.WARN, "[quonfig] a callback threw ${e.javaClass.name}")
                            }
                        }
                    }
                }
            return QuonfigCancellable {
                cancelled.set(true)
                job.cancel()
            }
        }

        /** A [Loader] for [context] with the transport options of [options] (the connect timeout is the request timeout, K6). */
        internal fun loaderFor(
            options: QuonfigOptions,
            context: QuonfigContext,
            client: HttpClient =
                UrlConnectionHttpClient(
                    connectTimeout = options.requestTimeout,
                    readTimeout = options.requestTimeout,
                    callTimeout = options.resourceTimeout,
                ),
        ): Loader =
            Loader(
                sdkKey = options.sdkKey,
                context = context,
                apiUrls = resolveApiUrls(options.domain, options.apiUrls),
                collectContextMode = options.collectContextMode,
                customHeaders = { options.customHeaders.headers() },
                client = client,
                logSink = options.logSink,
            )

        /** A per-(key, domain) cache namespace, hashed so the SDK key never lands on disk in clear text. */
        internal fun envKey(options: QuonfigOptions): String = sha256Hex("${options.sdkKey}|${options.domain}".toByteArray(Charsets.UTF_8))

        /**
         * The injectable assembly seam (sdk-swift `make`): builds the client from
         * a prebuilt [loader] and [persistence], runs the init state machine
         * (plan section 8), then starts polling at `options.pollInterval`.
         * [now] is a monotonic clock in milliseconds. The client's coroutines run
         * on [coroutineContext] under a child supervisor job. [telemetry], when
         * given, records exposed reads and runs its flush loop in that scope.
         */
        internal suspend fun make(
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
            callbackExecutor: Executor = MainThreadExecutor,
            telemetry: TelemetryReporter? = null,
            lifecycle: LifecycleProvider? = null,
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
                Quonfig(
                    options,
                    loader,
                    store,
                    persistence,
                    fingerprint,
                    initState,
                    scope,
                    pollScheduler,
                    authProbeDelay,
                    log,
                    ioContext,
                    callbackExecutor,
                    coroutineContext,
                    telemetry,
                )
            try {
                client.awaitFirstConfig(onInitFailure, cached != null, initTimeout, initRetryBackoff, now)
            } catch (e: Throwable) {
                // A FAIL throw or a cancelled WAIT: no client is returned, so nothing keeps running.
                client.abandon()
                throw e
            }
            // Foreground at launch (sdk-swift); the lifecycle then drives start/stop.
            client.poller.start(options.pollInterval)
            telemetry?.start(scope, ioContext)
            if (lifecycle != null) {
                val coordinator =
                    LifecycleCoordinator(
                        provider = lifecycle,
                        poller = client.poller,
                        pollInterval = options.pollInterval,
                        scope = scope,
                        log = log,
                        onBackground = { telemetry?.let { t -> withContext(ioContext) { t.flushOnBackground() } } },
                        pauseBackgroundWork = { telemetry?.pause() },
                        resumeBackgroundWork = { telemetry?.start(scope, ioContext) },
                    )
                client.lifecycle = coordinator
                coordinator.start()
                // A shutdown that raced the assignment would have missed it.
                if (client.isShutdown.get()) coordinator.stop()
            }
            return client
        }
    }
}
