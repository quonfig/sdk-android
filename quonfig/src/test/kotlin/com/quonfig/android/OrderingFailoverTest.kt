package com.quonfig.android

import com.quonfig.android.ScriptedHttpClient.Step
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The ITD chaos ordering scenarios o01-o05 as unit tests: hedged loader cycles
 * feeding the store's reject-older generation guard (plan section 7 "Reject-older
 * generation guard", section 11). Each poll is one `loadForCurrentContext` followed
 * by the guarded `Store.apply`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OrderingFailoverTest {
    private class Rig(
        val loader: Loader,
        val client: ScriptedHttpClient,
        val store: Store,
    ) {
        /** Installs that changed the resolved values (subscriber notifications). */
        var installs = 0

        init {
            store.subscribe { installs++ }
        }

        /** One poll: a hedged cycle, then the guarded install. Returns whether the values changed. */
        suspend fun poll(): Boolean = store.apply(loader.loadForCurrentContext().result.envelope)
    }

    private fun TestScope.rig(steps: Map<String, List<Step>>): Rig {
        val client = ScriptedHttpClient(steps) { testScheduler.currentTime }
        val loader =
            Loader(
                sdkKey = "qf_pk_k",
                context = sampleContext(),
                apiUrls = listOf("https://primary.quonfig.com", "https://secondary.quonfig.com"),
                client = client,
                userAgent = "test-agent",
                logSink = CapturingLogSink(),
            )
        return Rig(loader, client, Store(CapturingLogSink()))
    }

    private fun gen(
        g: Long,
        after: kotlin.time.Duration = 0.milliseconds,
    ) = Step.Respond(200, envelopeBody(g, value = g % 2 == 0L), after = after)

    private val refused = Step.Fail(ConnectException("Connection refused"))

    // o01: both fast, primary 41 and secondary 42. The fast primary wins and the secondary is never contacted.
    @Test
    fun o01FastPrimaryWinsAndSecondaryIsNeverContacted() =
        runTest {
            val rig = rig(mapOf("primary" to listOf(gen(41, 50.milliseconds)), "secondary" to listOf(gen(42))))
            repeat(3) { rig.poll() }
            assertEquals(41, rig.store.heldGeneration)
            assertEquals(1, rig.installs)
            assertTrue("zero contact with the cold-standby secondary", rig.client.callsTo("secondary").isEmpty())
        }

    // o02: established on primary 42; the primary is then refused and the secondary serves older 41. No regression.
    @Test
    fun o02EstablishedClientNeverRegressesOnFailover() =
        runTest {
            val rig = rig(mapOf("primary" to listOf(gen(42), refused), "secondary" to listOf(gen(41))))
            rig.poll()
            assertEquals(42, rig.store.heldGeneration)
            repeat(3) { assertFalse(rig.poll()) }
            assertEquals(42, rig.store.heldGeneration)
            assertTrue(rig.store.isEnabled("feature"))
            assertEquals(3, rig.client.callsTo("secondary").size)
        }

    // o03: primary newer (42) but 3s slow; the older secondary (41) wins the first race, then the primary heals forward.
    @Test
    fun o03LatePrimaryHealsForward() =
        runTest {
            val rig = rig(mapOf("primary" to listOf(gen(42, 3.seconds), gen(42)), "secondary" to listOf(gen(41))))
            rig.poll()
            assertEquals("a fresh client may seed off the older secondary", 41, rig.store.heldGeneration)
            rig.poll()
            assertEquals(42, rig.store.heldGeneration)
            rig.poll()
            assertEquals(42, rig.store.heldGeneration)
        }

    // o04: both serve 42. The second install is a no-op; no flap.
    @Test
    fun o04SameGenerationIsANoOp() =
        runTest {
            val rig = rig(mapOf("primary" to listOf(gen(42, 3.seconds), refused), "secondary" to listOf(gen(42))))
            repeat(4) { rig.poll() }
            assertEquals(42, rig.store.heldGeneration)
            assertEquals("only the first install notifies", 1, rig.installs)
        }

    // o05: primary older (41) and 3s slow; the newer secondary (42) seeds the client and a later 41 never regresses it.
    @Test
    fun o05NewerSecondaryHoldsAgainstLateOlderPrimary() =
        runTest {
            val rig = rig(mapOf("primary" to listOf(gen(41, 3.seconds), gen(41)), "secondary" to listOf(gen(42))))
            rig.poll()
            assertEquals(42, rig.store.heldGeneration)
            assertEquals(
                2000L,
                rig.client
                    .callsTo("secondary")
                    .single()
                    .startedAtMs,
            )
            repeat(2) { assertFalse(rig.poll()) }
            assertEquals(42, rig.store.heldGeneration)
            assertTrue(rig.store.isEnabled("feature"))
        }
}
