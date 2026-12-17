package com.quonfig.android

import com.quonfig.android.ScriptedHttpClient.Step
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The Java callback twins of the suspend API: results arrive through the callback executor (the main thread in production). */
@OptIn(ExperimentalCoroutinesApi::class)
class AsyncTwinsTest {
    private val alice = user("alice")
    private val bob = user("bob")

    private fun routed() =
        ContextRoutingClient().apply {
            route(alice, "alice")
            route(bob, "bob")
        }

    @Test
    fun waitForReadyAsyncRunsAtOnceWhenReady() =
        runTest {
            val main = QueueExecutor()
            val q = makeTestClient(routed(), alice, executor = main)
            val fired = AtomicInteger()
            q.waitForReadyAsync { fired.incrementAndGet() }
            assertEquals("posted, not run inline", 0, fired.get())
            main.drain()
            assertEquals(1, fired.get())
            q.shutdown()
        }

    @Test
    fun waitForReadyAsyncWaitsForTheFirstConfigAndCanBeCancelled() =
        runTest {
            val client =
                HandlerHttpClient {
                    _,
                    _,
                    ->
                    Step.Respond(200, ContextRoutingClient.whoBody("late", 0), after = 1_000.milliseconds)
                }
            val main = DirectExecutor()
            val q = makeTestClient(client, alice, mode = OnInitFailure.CONTINUE, initTimeout = 100.milliseconds, executor = main)
            val fired = AtomicInteger()
            val cancelled = AtomicInteger()
            q.waitForReadyAsync { fired.incrementAndGet() }
            q.waitForReadyAsync { cancelled.incrementAndGet() }.cancel()
            assertEquals(0, fired.get())
            advanceTimeBy(2.seconds)
            runCurrent()
            assertTrue(q.isReady)
            assertEquals(1, fired.get())
            assertEquals("a cancelled wait is never called", 0, cancelled.get())
            q.shutdown()
        }

    @Test
    fun updateContextAsyncCompletesAfterTheFetchWithNoError() =
        runTest {
            val q = makeTestClient(routed(), alice)
            val done = AtomicInteger()
            val error = AtomicReference<Throwable?>()
            q.updateContextAsync(bob) { e ->
                error.set(e)
                done.incrementAndGet()
            }
            runCurrent()
            assertEquals(1, done.get())
            assertNull(error.get())
            assertEquals("bob", q.string("who", "default"))
            q.shutdown()
        }

    @Test
    fun updateContextAsyncReportsAShutDownClient() =
        runTest {
            val q = makeTestClient(routed(), alice)
            q.shutdown()
            val error = AtomicReference<Throwable?>()
            q.updateContextAsync(bob) { error.set(it) }
            runCurrent()
            assertTrue(error.get() is IllegalStateException)
        }

    @Test
    fun cancellingUpdateContextAsyncSkipsTheCallback() =
        runTest {
            val mock = routed()
            mock.hold("bob")
            val q = makeTestClient(mock, alice)
            val done = AtomicInteger()
            val handle = q.updateContextAsync(bob) { done.incrementAndGet() }
            runCurrent()
            handle.cancel()
            runCurrent()
            assertEquals(0, done.get())
            assertEquals("the switch itself still happened", "default", q.string("who", "default"))
            q.shutdown()
        }

    @Test
    fun cancellingUpdateContextAsyncBeforeItStartsStillSwitches() =
        runTest {
            val q = makeTestClient(routed(), alice)
            val done = AtomicInteger()
            q.updateContextAsync(bob) { done.incrementAndGet() }.cancel()
            runCurrent()
            assertEquals("the switch itself still happened", bob.encodedPathSegment(), q.context.encodedPathSegment())
            assertEquals("bob", q.string("who", "default"))
            assertEquals(0, done.get())
            q.shutdown()
        }

    @Test
    fun cancellingAfterTheCallbackIsPostedSkipsIt() =
        runTest {
            val main = QueueExecutor()
            val q = makeTestClient(routed(), alice, executor = main)
            val done = AtomicInteger()
            val handle = q.updateContextAsync(bob) { done.incrementAndGet() }
            runCurrent()
            assertEquals("the callback is posted", 1, main.size)
            handle.cancel()
            main.drain()
            assertEquals("a cancel before the main thread runs it skips it", 0, done.get())
            q.shutdown()
        }

    @Test
    fun shutdownAsyncCallsBackOnceStopped() =
        runTest {
            val q = makeTestClient(routed(), alice)
            val error = AtomicReference<Throwable?>(IllegalStateException("not called"))
            q.shutdownAsync { error.set(it) }
            runCurrent()
            assertNull(error.get())
            q.shutdownAsync()
            runCurrent()
        }
}
