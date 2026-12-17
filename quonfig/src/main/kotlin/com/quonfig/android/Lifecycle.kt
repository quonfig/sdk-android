package com.quonfig.android

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The process lifecycle state the SDK cares about. */
internal enum class ProcessLifecycleState {
    /** Never initialized: androidx.startup did not run `ProcessLifecycleInitializer`. */
    INITIALIZED,

    /** Initialized, no Activity started: the app is in the background. */
    CREATED,

    /** At least one Activity is started: the app is in the foreground. */
    STARTED,
}

/** Receives foreground (ON_START) and background (ON_STOP) events. */
internal interface LifecycleListener {
    fun onForeground()

    fun onBackground()

    /**
     * The observer is registered; [state] is read on the main thread right after
     * `addObserver`, which replays ON_START (if started) but never ON_STOP.
     */
    fun onRegistered(state: ProcessLifecycleState)
}

/**
 * The app-lifecycle seam (sdk-swift `LifecycleProvider`). The Android one is
 * [ProcessLifecycleProvider]; tests drive a fake.
 */
internal interface LifecycleProvider {
    /** The state now. */
    val state: ProcessLifecycleState

    /** Deliver events to [listener] until the returned handle is closed. May throw. */
    fun observe(listener: LifecycleListener): AutoCloseable
}

/**
 * `ProcessLifecycleOwner`: ON_START when the first Activity starts, ON_STOP
 * about 700ms after the last one stops. It reflects the main process only.
 * The observer is added and removed through a main-thread `Handler.post`, so
 * the SDK never waits on the main thread.
 */
internal class ProcessLifecycleProvider : LifecycleProvider {
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val lifecycle: Lifecycle get() = ProcessLifecycleOwner.get().lifecycle

    override val state: ProcessLifecycleState
        get() =
            when {
                lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) -> ProcessLifecycleState.STARTED
                lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED) -> ProcessLifecycleState.CREATED
                else -> ProcessLifecycleState.INITIALIZED
            }

    override fun observe(listener: LifecycleListener): AutoCloseable {
        val observer =
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) = listener.onForeground()

                override fun onStop(owner: LifecycleOwner) = listener.onBackground()
            }
        val closed = AtomicBoolean(false)
        mainHandler.post {
            if (!closed.get()) {
                lifecycle.addObserver(observer)
                listener.onRegistered(state)
            }
        }
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) mainHandler.post { lifecycle.removeObserver(observer) }
        }
    }
}

/**
 * Wires the process lifecycle to the poll loop and telemetry (plan section 9;
 * sdk-swift `LifecycleCoordinator`):
 *
 * - ON_START (foreground): one immediate refetch, then the poll restarts.
 *   Registering while already started does not refetch: the first config is
 *   init's job.
 * - ON_STOP (background): polling and the telemetry loop
 *   ([pauseBackgroundWork]) stop at once, then [onBackground] runs the
 *   telemetry flush in the client's [scope]. No background work (D7).
 * - Registered while CREATED (a process woken in the background by a
 *   receiver or WorkManager, or one that left the foreground before the
 *   observer was added): polling and the telemetry loop stop, with no flush.
 *   ON_START (foreground) restarts both ([resumeBackgroundWork]).
 * - Every event bumps an epoch, so a stale foreground cannot restart polling
 *   after a later background or [stop].
 * - If the lifecycle is still INITIALIZED [stuckCheckDelay] after [start]
 *   (androidx.startup's provider removed from the manifest), one WARN; the
 *   app is then treated as foreground: polling keeps running and there is no
 *   ON_STOP flush (the disk queue and the next start cover telemetry).
 */
internal class LifecycleCoordinator(
    private val provider: LifecycleProvider,
    private val poller: Poller,
    private val pollInterval: Duration,
    private val scope: CoroutineScope,
    private val log: QuonfigLogSink,
    private val onBackground: suspend () -> Unit,
    private val pauseBackgroundWork: () -> Unit = {},
    private val resumeBackgroundWork: () -> Unit = {},
    private val stuckCheckDelay: Duration = STUCK_CHECK_DELAY,
) : LifecycleListener {
    private val lock = Any()
    private var started = false
    private var epoch = 0L
    private var foreground = false
    private var sawEvent = false
    private var handle: AutoCloseable? = null
    private var stuckCheck: Job? = null

    /** Begin observing. Polling was started by init (the foreground is assumed, as in sdk-swift). Idempotent. */
    fun start() {
        synchronized(lock) {
            if (started) return
            started = true
            epoch++
            // Already started: the ON_START that registration delivers is not a new foreground.
            foreground = provider.state == ProcessLifecycleState.STARTED
        }
        val h =
            try {
                provider.observe(this)
            } catch (e: RuntimeException) {
                emitSafely(
                    log,
                    QuonfigLogLevel.WARN,
                    "[quonfig] could not observe the process lifecycle (${e.javaClass.simpleName});" +
                        " polling runs continuously and telemetry is not flushed on background.",
                )
                null
            }
        synchronized(lock) {
            if (!started) {
                h?.close()
                return
            }
            handle = h
            if (h != null) stuckCheck = scope.launch { checkStuck() }
        }
    }

    /** Stop observing; later and pending events do nothing. Polling itself is the client's to stop. */
    fun stop() {
        val (h, job) =
            synchronized(lock) {
                started = false
                epoch++
                (handle to stuckCheck).also {
                    handle = null
                    stuckCheck = null
                }
            }
        job?.cancel()
        try {
            h?.close()
        } catch (e: RuntimeException) {
            // Removing the observer is best effort.
        }
    }

    override fun onForeground() {
        val e =
            synchronized(lock) {
                if (!started) return
                sawEvent = true
                if (foreground) return
                foreground = true
                ++epoch
            }
        resumeBackgroundWork()
        scope.launch {
            poller.refreshNow()
            synchronized(lock) { if (started && epoch == e) poller.start(pollInterval) }
        }
    }

    override fun onBackground() {
        synchronized(lock) {
            if (!started) return
            sawEvent = true
            foreground = false
            epoch++
            // Stop first: the seconds before the process freezes are not spent polling.
            poller.stop()
            pauseBackgroundWork()
        }
        scope.launch { onBackground.invoke() }
    }

    override fun onRegistered(state: ProcessLifecycleState) {
        if (state != ProcessLifecycleState.CREATED) return
        synchronized(lock) {
            if (!started) return
            foreground = false
            epoch++
            poller.stop()
            pauseBackgroundWork()
        }
    }

    private suspend fun checkStuck() {
        delay(stuckCheckDelay)
        val stuck = synchronized(lock) { started && !sawEvent } && provider.state == ProcessLifecycleState.INITIALIZED
        if (!stuck) return
        emitSafely(
            log,
            QuonfigLogLevel.WARN,
            "[quonfig] the process lifecycle has not started ${stuckCheckDelay.inWholeSeconds}s after init:" +
                " androidx.startup's InitializationProvider (androidx.lifecycle.ProcessLifecycleInitializer)" +
                " looks removed from the merged manifest. Treating the app as foreground: polling keeps" +
                " running and telemetry is not flushed when the app goes to the background.",
        )
    }

    internal companion object {
        val STUCK_CHECK_DELAY: Duration = 10.seconds
    }
}
