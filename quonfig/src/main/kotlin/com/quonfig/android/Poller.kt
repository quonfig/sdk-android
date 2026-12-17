package com.quonfig.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A scheduled poll wait the poller can cancel. */
internal fun interface PollTimer {
    fun cancel()
}

/**
 * Where the poller schedules its waits: the poll cadence and, while
 * auth-failed, the slow probe (sdk-swift `PollScheduler`). Production uses
 * [CoroutinePollScheduler]; tests inject a manual scheduler that records each
 * requested wait and fires it on demand.
 */
internal interface PollScheduler {
    /**
     * Run [handler] once [after] from now, and then every [after] when
     * [repeating], until the returned timer is cancelled.
     */
    fun schedule(
        after: Duration,
        repeating: Boolean,
        handler: suspend () -> Unit,
    ): PollTimer
}

/**
 * [PollScheduler] on the client's coroutine scope. Each tick runs its handler
 * in a coroutine of its own, so the cadence does not stretch while a fetch is
 * slow (overlapping ticks fold into the poller's follow-up) and cancelling the
 * timer never cancels a fetch already running.
 */
internal class CoroutinePollScheduler(
    private val scope: CoroutineScope,
) : PollScheduler {
    override fun schedule(
        after: Duration,
        repeating: Boolean,
        handler: suspend () -> Unit,
    ): PollTimer {
        val job =
            scope.launch {
                do {
                    delay(after)
                    scope.launch { handler() }
                } while (repeating)
            }
        return PollTimer { job.cancel() }
    }
}

/**
 * The polling loop behind periodic `eval-with-context` refreshes. Port of
 * sdk-swift `Poller.swift` (plan section 7, Polling):
 *
 * - [start] is idempotent: it cancels any timer before scheduling one. An
 *   interval `<= 0` disables polling. The first tick is one interval after
 *   start; the immediate fetch belongs to init or foreground ([refreshNow]).
 * - At most one fetch in flight. Ticks and refreshes that arrive meanwhile
 *   fold into one follow-up fetch.
 * - A generation counter, bumped by [start], [stop] and [updateContext],
 *   makes a stale tick do nothing. [stop] drops an armed follow-up.
 * - The fetch closure reads the current context itself; judging whether a
 *   result still belongs to the current context is the closure's job.
 * - A context switch cancels the fetch in flight (its result belongs to the
 *   old context), so the new context's fetch never waits behind a hung one.
 *   This is stronger than sdk-swift, whose follow-up waits for the old fetch
 *   (plan section 9, D11/N4).
 * - Auth-failure rule R1-R5: a poll cycle (a tick or a probe) the loader
 *   rejects as [AuthRejectedException] swaps the cadence for one probe every
 *   max(T in [150s, 300s], interval), logs one ERROR, and the first accepted
 *   fetch logs one INFO and resumes the cadence. A [refreshNow] (foreground
 *   catch-up, context switch) never enters. [stop] keeps the flag, so a
 *   background/foreground pair keeps probing slowly.
 *
 * State is guarded by [lock]; the fetch itself runs outside it.
 */
internal class Poller(
    private val fetch: suspend () -> Unit,
    private val scheduler: PollScheduler,
    logSink: QuonfigLogSink? = null,
    private val authProbeDelay: () -> Duration = { randomAuthProbeDelay() },
) {
    private val log: QuonfigLogSink = logSink ?: AndroidLogSink
    private val lock = Any()
    private var timer: PollTimer? = null
    private var interval: Duration? = null
    private var generation = 0L
    private var fetching = false
    private var pendingFollowUp = false
    private var authFailed = false
    private var fetches = 0
    private var inFlight: Job? = null

    /** Whether a poll timer (or probe) is scheduled. */
    val isRunning: Boolean get() = synchronized(lock) { timer != null }

    /** The interval polling runs at, or null when stopped. */
    val currentInterval: Duration? get() = synchronized(lock) { interval }

    // Test hooks.
    val fetchCount: Int get() = synchronized(lock) { fetches }
    val isAuthFailed: Boolean get() = synchronized(lock) { authFailed }
    val isFetching: Boolean get() = synchronized(lock) { fetching }
    val hasPendingFollowUp: Boolean get() = synchronized(lock) { pendingFollowUp }
    val currentGeneration: Long get() = synchronized(lock) { generation }

    /** Start (or restart) polling at [interval]. `<= 0` only stops. */
    fun start(interval: Duration) {
        synchronized(lock) { startLocked(interval) }
    }

    /** Stop polling: cancel the timer, bump the generation and drop an armed follow-up. A fetch in flight still finishes. */
    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    /**
     * The polled context changed: restart the timer at the same interval and
     * run one immediate refetch. If a fetch for the old context is in flight,
     * the refetch is its follow-up and this returns without waiting for it.
     */
    suspend fun updateContext() {
        fetchForGeneration(beginContextSwitch())
    }

    /**
     * The synchronous half of [updateContext]: restart the timer at the same
     * interval and cancel the fetch in flight. Returns the generation to pass
     * to [fetchForGeneration].
     */
    fun beginContextSwitch(): Long =
        synchronized(lock) {
            val resume = interval
            stopLocked()
            if (resume != null) startLocked(resume)
            inFlight?.cancel()
            generation
        }

    /**
     * Fetch for [gen] (or arm the follow-up). Returns false, doing nothing, when
     * the generation moved on: a later switch, start, stop or auth-failed rearm.
     */
    suspend fun fetchForGeneration(gen: Long): Boolean = runFetch(gen, pollCycle = false)

    /** Fetch now (or arm the one follow-up if a fetch is in flight). Never enters auth-failed. */
    suspend fun refreshNow() {
        runFetch(currentGeneration, pollCycle = false)
    }

    private fun startLocked(interval: Duration) {
        stopLocked()
        if (interval <= Duration.ZERO) return
        this.interval = interval
        if (authFailed) armProbeLocked(interval) else armPollLocked(interval)
    }

    private fun stopLocked() {
        generation++
        pendingFollowUp = false
        interval = null
        timer?.cancel()
        timer = null
    }

    private fun armPollLocked(interval: Duration) {
        val gen = generation
        timer = scheduler.schedule(interval, repeating = true) { tick(gen) }
    }

    /** One probe at max(T, interval), T re-drawn each time: no doubling, no give-up (R3). */
    private fun armProbeLocked(interval: Duration) {
        val gen = generation
        val delay = maxOf(authProbeDelay(), interval)
        timer = scheduler.schedule(delay, repeating = false) { probe(gen) }
    }

    /** Replace the live timer (if polling runs) under a new generation; an armed follow-up is kept. */
    private fun rearmLocked(arm: (Duration) -> Unit) {
        val current = interval ?: return
        generation++
        timer?.cancel()
        timer = null
        arm(current)
    }

    private suspend fun tick(gen: Long) {
        runFetch(gen, pollCycle = true)
    }

    private suspend fun probe(gen: Long) {
        runFetch(gen, pollCycle = true)
        synchronized(lock) {
            val current = interval
            if (authFailed && gen == generation && current != null) armProbeLocked(current)
        }
    }

    /**
     * The dedup and coalesce core. Only a poll cycle can enter auth-failed
     * (R2); any accepted fetch exits it. Returns false when [gen] is stale and
     * nothing ran or was armed.
     */
    private suspend fun runFetch(
        gen: Long,
        pollCycle: Boolean,
    ): Boolean {
        synchronized(lock) {
            if (gen != generation) return false
            if (fetching) {
                pendingFollowUp = true
                return true
            }
            fetching = true
        }
        var isPollCycle = pollCycle
        var finished = false
        try {
            while (true) {
                synchronized(lock) {
                    pendingFollowUp = false
                    fetches++
                }
                val line =
                    try {
                        fetchCancellable()
                        synchronized(lock) { if (authFailed) exitAuthFailedLocked() else null }
                    } catch (e: CancellationException) {
                        // A context switch cancelled this fetch: go on to the follow-up it armed.
                        // Anything else (shutdown, the caller cancelled) ends the loop.
                        if (!currentCoroutineContext().isActive) throw e
                        null
                    } catch (e: Exception) {
                        // A failed poll is non-fatal: the store keeps serving and the timer keeps running.
                        synchronized(lock) {
                            if (e is AuthRejectedException && isPollCycle && !authFailed) {
                                enterAuthFailedLocked(e)
                            } else if (authFailed) {
                                val detail = if (e is AuthRejectedException) " status=${e.status} host=${e.host}" else ""
                                QuonfigLogLevel.DEBUG to "quonfig: auth-failed probe rejected; retrying later$detail"
                            } else {
                                null
                            }
                        }
                    }
                if (line != null) emitSafely(log, line.first, line.second)
                // A coalesced follow-up is a refresh, not a poll cycle. stop() clears
                // pendingFollowUp, so one still armed belongs to the current generation.
                isPollCycle = false
                synchronized(lock) {
                    if (!pendingFollowUp) {
                        fetching = false
                        finished = true
                        return true
                    }
                }
            }
        } finally {
            // Cancelled mid-fetch (shutdown): the next refresh must not see a fetch in flight.
            if (!finished) synchronized(lock) { fetching = false }
        }
    }

    /** Runs [fetch] as a child job a context switch can cancel without cancelling this loop. */
    private suspend fun fetchCancellable() =
        coroutineScope {
            val job = async(start = CoroutineStart.LAZY) { fetch() }
            synchronized(lock) { inFlight = job }
            try {
                job.await()
            } finally {
                synchronized(lock) { if (inFlight === job) inFlight = null }
            }
        }

    private fun enterAuthFailedLocked(rejected: AuthRejectedException): Pair<QuonfigLogLevel, String> {
        authFailed = true
        rearmLocked { armProbeLocked(it) }
        return QuonfigLogLevel.ERROR to
            "quonfig: config fetch rejected: the SDK key is invalid or revoked (check the SDK key)" +
            " status=${rejected.status} host=${rejected.host}"
    }

    private fun exitAuthFailedLocked(): Pair<QuonfigLogLevel, String> {
        authFailed = false
        rearmLocked { armPollLocked(it) }
        return QuonfigLogLevel.INFO to "quonfig: config fetch accepted; leaving auth-failed and resuming polling"
    }

    companion object {
        /** Bounds of the auth-failed probe period T (auth-failure rule R3). */
        val AUTH_PROBE_MIN: Duration = 150.seconds
        val AUTH_PROBE_MAX: Duration = 300.seconds

        /** T uniform in [150s, 300s], re-drawn for every probe. */
        fun randomAuthProbeDelay(): Duration =
            Random
                .nextLong(AUTH_PROBE_MIN.inWholeMilliseconds, AUTH_PROBE_MAX.inWholeMilliseconds + 1)
                .milliseconds
    }
}
