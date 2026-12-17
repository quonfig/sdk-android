package com.quonfig.android

import com.quonfig.android.ScriptedHttpClient.Step
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/**
 * Change notification (plan section 6, Observation): `subscribe` listeners are
 * change-only and delivered through the callback executor (the main thread in
 * production); `changes` bumps once per applied change. Ports sdk-swift
 * `QuonfigClientTests.testSubscribeFiresOnChange`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubscribeTest {
    private val ctx = user("u_1")

    private fun body(value: String) = ContextRoutingClient.whoBody(value, 0)

    /** Serves [value]'s current body on every request. */
    private class Switchable(
        var value: String,
    ) {
        val client = HandlerHttpClient { _, _ -> Step.Respond(200, ContextRoutingClient.whoBody(value, 0)) }
    }

    @Test
    fun subscribeFiresOnChangeOnlyAndCloseUnsubscribes() =
        runTest {
            val server = Switchable("one")
            val q = makeTestClient(server.client, ctx)
            val fired = AtomicInteger()
            val sub = q.subscribe { fired.incrementAndGet() }

            q.refreshForTesting()
            assertEquals("an unchanged poll does not notify", 0, fired.get())

            server.value = "two"
            q.refreshForTesting()
            assertEquals(1, fired.get())
            assertEquals("two", q.string("who", "default"))

            sub.close()
            sub.close()
            server.value = "three"
            q.refreshForTesting()
            assertEquals("a closed subscription is not called", 1, fired.get())
            q.shutdown()
        }

    @Test
    fun listenersAreDeliveredThroughTheCallbackExecutor() =
        runTest {
            val server = Switchable("one")
            val main = QueueExecutor()
            val q = makeTestClient(server.client, ctx, executor = main)
            val fired = AtomicInteger()
            q.subscribe { fired.incrementAndGet() }

            server.value = "two"
            q.refreshForTesting()
            assertEquals("not run on the fetching thread", 0, fired.get())
            assertEquals(1, main.size)
            main.drain()
            assertEquals(1, fired.get())
            q.shutdown()
        }

    @Test
    fun closeAfterAChangeIsPostedSkipsTheListener() =
        runTest {
            val server = Switchable("one")
            val main = QueueExecutor()
            val q = makeTestClient(server.client, ctx, executor = main)
            val fired = AtomicInteger()
            val sub = q.subscribe { fired.incrementAndGet() }

            server.value = "two"
            q.refreshForTesting()
            assertEquals("the change is posted", 1, main.size)
            sub.close()
            main.drain()
            assertEquals("a listener closed before the main thread runs it is not called", 0, fired.get())
            q.shutdown()
        }

    @Test
    fun aThrowingListenerDoesNotStopTheOthers() =
        runTest {
            val server = Switchable("one")
            val logs = CapturingLogSink()
            val q = makeTestClient(server.client, ctx, logs = logs)
            val fired = AtomicInteger()
            q.subscribe { error("listener bug") }
            q.subscribe { fired.incrementAndGet() }

            server.value = "two"
            q.refreshForTesting()
            assertEquals(1, fired.get())
            assertEquals(1, logs.count(QuonfigLogLevel.WARN, "IllegalStateException"))
            assertFalse("the message is never logged", logs.all().contains("listener bug"))
            q.shutdown()
        }

    @Test
    fun changesBumpsOncePerAppliedChange() =
        runTest {
            val server = Switchable("one")
            val q = makeTestClient(server.client, ctx)
            val start = q.changes.value

            q.refreshForTesting()
            assertEquals("an unchanged poll leaves the counter", start, q.changes.value)

            server.value = "two"
            q.refreshForTesting()
            assertEquals(start + 1, q.changes.value)

            q.updateContext(user("u_2"))
            assertEquals("the switch to defaults is one change, its fetch another", start + 3, q.changes.value)
            q.shutdown()
        }

    @Test
    fun firstApplyOnAContinueClientNotifiesAndBumps() =
        runTest {
            val client =
                HandlerHttpClient { _, _ -> Step.Respond(200, body("late"), after = 1_000.milliseconds) }
            val q = makeTestClient(client, ctx, mode = OnInitFailure.CONTINUE, initTimeout = 100.milliseconds)
            assertFalse(q.isReady)
            assertEquals(0L, q.changes.value)
            val fired = AtomicInteger()
            q.subscribe { fired.incrementAndGet() }
            val ready = async { q.waitForReady() }
            ready.await()
            runCurrent()
            assertTrue(q.isReady)
            assertEquals(1, fired.get())
            assertEquals(1L, q.changes.value)
            assertNull(q.json("missing"))
            q.shutdown()
        }
}
