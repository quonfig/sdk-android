package com.quonfig.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.time.Duration.Companion.seconds

/**
 * The process-lifecycle seam (plan section 9, TDD step 11; sdk-swift
 * `LifecycleTests`), driven through a fake provider: foreground refetches and
 * restarts polling, background stops polling and flushes telemetry, an epoch
 * drops stale work, and a lifecycle that never starts logs one WARN.
 */
class LifecycleTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Rig(
        val provider: FakeLifecycleProvider,
        val poller: Poller,
        val coordinator: LifecycleCoordinator,
        val logs: CapturingLogSink,
    ) {
        @Volatile var flushes = 0

        @Volatile var gate: CompletableDeferred<Unit>? = null

        @Volatile var pauses = 0

        @Volatile var resumes = 0
    }

    private fun TestScope.rig(
        state: ProcessLifecycleState = ProcessLifecycleState.STARTED,
        provider: FakeLifecycleProvider = FakeLifecycleProvider(state),
        scope: CoroutineScope = backgroundScope,
    ): Rig {
        val logs = CapturingLogSink()
        lateinit var r: Rig
        val poller = Poller(fetch = { r.gate?.await() }, scheduler = ManualPollScheduler(), logSink = logs)
        val coordinator =
            LifecycleCoordinator(
                provider = provider,
                poller = poller,
                pollInterval = 60.seconds,
                scope = scope,
                log = logs,
                onBackground = { r.flushes++ },
                pauseBackgroundWork = { r.pauses++ },
                resumeBackgroundWork = { r.resumes++ },
            )
        r = Rig(provider, poller, coordinator, logs)
        // The client starts polling at init, assuming the foreground (sdk-swift).
        poller.start(60.seconds)
        return r
    }

    @Test
    fun registeringWhileStartedDoesNotRefetch() =
        runTest {
            val r = rig()
            r.coordinator.start()
            testScheduler.runCurrent()
            assertEquals(1, r.provider.observeCount)
            assertEquals(0, r.poller.fetchCount)
            assertTrue(r.poller.isRunning)
        }

    @Test
    fun backgroundStopsPollingThenFlushesTelemetry() =
        runTest {
            val r = rig()
            r.coordinator.start()
            r.provider.background()
            // Polling stops on the callback itself, before the flush runs.
            assertFalse(r.poller.isRunning)
            testScheduler.runCurrent()
            assertEquals(1, r.flushes)
            assertEquals(0, r.poller.fetchCount)
        }

    @Test
    fun foregroundRefetchesAtOnceAndRestartsPolling() =
        runTest {
            val r = rig()
            r.coordinator.start()
            r.provider.background()
            r.provider.foreground()
            testScheduler.runCurrent()
            assertEquals(1, r.poller.fetchCount)
            assertTrue(r.poller.isRunning)
            assertEquals(60.seconds, r.poller.currentInterval)
        }

    @Test
    fun aCatchUpThatLandsAfterALaterBackgroundDoesNotRestartPolling() =
        runTest {
            val r = rig()
            r.coordinator.start()
            r.provider.background()
            r.gate = CompletableDeferred()
            r.provider.foreground()
            testScheduler.runCurrent()
            assertTrue(r.poller.isFetching)
            r.provider.background()
            r.gate!!.complete(Unit)
            testScheduler.runCurrent()
            assertFalse("a stale foreground must not restart polling", r.poller.isRunning)
            assertEquals(2, r.flushes)
        }

    @Test
    fun theFirstForegroundOfAProcessStartedInTheBackgroundRefetches() =
        runTest {
            val r = rig(ProcessLifecycleState.CREATED)
            r.coordinator.start()
            testScheduler.runCurrent()
            assertEquals(0, r.poller.fetchCount)
            // A process woken in the background (receiver, WorkManager) does not poll (D7).
            assertFalse(r.poller.isRunning)
            r.provider.foreground()
            testScheduler.runCurrent()
            assertEquals(1, r.poller.fetchCount)
            assertTrue(r.poller.isRunning)
        }

    @Test
    fun registeringInTheBackgroundStopsPollingWithoutAFlush() =
        runTest {
            val r = rig(ProcessLifecycleState.CREATED)
            r.coordinator.start()
            testScheduler.runCurrent()
            assertFalse("no background polling (D7)", r.poller.isRunning)
            assertEquals(0, r.flushes)
            assertEquals(1, r.pauses)
        }

    @Test
    fun goingToTheBackgroundBeforeTheObserverIsAddedStopsPolling() =
        runTest {
            val provider = FakeLifecycleProvider(ProcessLifecycleState.STARTED, deferRegistration = true)
            val r = rig(provider = provider)
            r.coordinator.start()
            // The app leaves the foreground before the main thread adds the observer:
            // addObserver replays ON_CREATE only, never ON_STOP.
            provider.state = ProcessLifecycleState.CREATED
            provider.register()
            testScheduler.runCurrent()
            assertFalse(r.poller.isRunning)
            assertEquals(0, r.flushes)
        }

    @Test
    fun anUninitializedLifecycleAtRegistrationKeepsPolling() =
        runTest {
            val r = rig(ProcessLifecycleState.INITIALIZED)
            r.coordinator.start()
            testScheduler.runCurrent()
            assertTrue(r.poller.isRunning)
            assertEquals(0, r.pauses)
        }

    @Test
    fun backgroundPausesTelemetryAndForegroundResumesIt() =
        runTest {
            val r = rig()
            r.coordinator.start()
            r.provider.background()
            assertEquals(1, r.pauses)
            assertEquals(0, r.resumes)
            r.provider.foreground()
            assertEquals(1, r.resumes)
        }

    @Test
    fun stopUnregistersAndIgnoresLaterEvents() =
        runTest {
            val r = rig()
            r.coordinator.start()
            r.coordinator.stop()
            assertEquals(1, r.provider.closeCount)
            r.coordinator.onBackground()
            r.coordinator.onForeground()
            testScheduler.runCurrent()
            assertEquals(0, r.flushes)
            assertEquals(0, r.poller.fetchCount)
        }

    @Test
    fun aLifecycleThatNeverStartsLogsOneWarnAndKeepsPolling() =
        runTest {
            val r = rig(ProcessLifecycleState.INITIALIZED)
            r.coordinator.start()
            advance(9_999)
            assertEquals(0, r.logs.count(QuonfigLogLevel.WARN))
            advance(1)
            assertEquals(1, r.logs.count(QuonfigLogLevel.WARN, "InitializationProvider"))
            advance(60_000)
            assertEquals(1, r.logs.count(QuonfigLogLevel.WARN))
            assertTrue(r.poller.isRunning)
        }

    @Test
    fun aProcessThatIsMerelyInTheBackgroundDoesNotWarn() =
        runTest {
            val r = rig(ProcessLifecycleState.CREATED)
            r.coordinator.start()
            advance(20_000)
            assertEquals(0, r.logs.count(QuonfigLogLevel.WARN))
        }

    @Test
    fun aRegistrationFailureIsLoggedAndPollingContinues() =
        runTest {
            val provider = FakeLifecycleProvider(failObserve = true)
            val r = rig(provider = provider)
            r.coordinator.start()
            assertEquals(1, r.logs.count(QuonfigLogLevel.WARN, "lifecycle"))
            assertTrue(r.poller.isRunning)
        }

    @Test
    fun theClientFlushesTelemetryOnBackgroundAndUnregistersOnShutdown() =
        runTest {
            val f = telemetryFixture(tmp.newFolder(), startLoop = false)
            val provider = FakeLifecycleProvider()
            val routes = ContextRoutingClient().apply { route(user("u1"), "alice") }
            val q = makeTestClient(routes, user("u1"), telemetry = f.reporter, lifecycle = provider)
            assertEquals(1, provider.observeCount)
            assertEquals("alice", q.string("who", "none"))
            assertTrue(f.reporter.isRunning)
            provider.background()
            testScheduler.runCurrent()
            assertEquals(1, f.stub.postCount)
            // The tick loop does not keep retrying from the background (D7).
            assertFalse(f.reporter.isRunning)
            provider.foreground()
            testScheduler.runCurrent()
            assertTrue(f.reporter.isRunning)
            q.shutdown()
            assertEquals(1, provider.closeCount)
        }
}

/**
 * A [LifecycleProvider] the test drives. Registration replays ON_START when
 * STARTED, as `addObserver` does, then reports the state it registered in.
 * With [deferRegistration] that happens on [register], like the main-thread post.
 */
internal class FakeLifecycleProvider(
    @Volatile override var state: ProcessLifecycleState = ProcessLifecycleState.STARTED,
    private val failObserve: Boolean = false,
    private val deferRegistration: Boolean = false,
) : LifecycleProvider {
    @Volatile private var listener: LifecycleListener? = null

    @Volatile private var pending: LifecycleListener? = null

    @Volatile var observeCount: Int = 0

    @Volatile var closeCount: Int = 0

    override fun observe(listener: LifecycleListener): AutoCloseable {
        if (failObserve) throw IllegalStateException("no lifecycle")
        observeCount++
        pending = listener
        if (!deferRegistration) register()
        return AutoCloseable {
            closeCount++
            pending = null
            this.listener = null
        }
    }

    fun register() {
        val l = pending ?: return
        pending = null
        listener = l
        val s = state
        if (s == ProcessLifecycleState.STARTED) l.onForeground()
        l.onRegistered(s)
    }

    fun foreground() {
        state = ProcessLifecycleState.STARTED
        listener?.onForeground()
    }

    fun background() {
        state = ProcessLifecycleState.CREATED
        listener?.onBackground()
    }
}
