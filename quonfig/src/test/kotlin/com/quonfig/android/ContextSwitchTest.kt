package com.quonfig.android

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Context switching (plan section 9). Port of sdk-swift
 * `ContextSwitchTests.swift`, plus the D11/N4 rule: `updateContext` returns
 * only after the new context's fetch has applied or failed, and a superseded
 * call returns as soon as the later switch replaces it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContextSwitchTest {
    private val alice = user("alice")
    private val bob = user("bob")
    private val carol = user("carol")
    private val envKey = Quonfig.envKey(testOptions())

    private fun fp(ctx: QuonfigContext) = ContextFingerprintFn.DEFAULT.fingerprint(ctx)

    private fun InMemoryPersistence.who(ctx: QuonfigContext): String? =
        (
            load(envKey, fp(ctx))
                ?.evaluations
                ?.get("who")
                ?.value
                ?.value as? JsonValue.Str
        )?.value

    private fun Quonfig.who() = string("who", "default")

    private fun routed(vararg users: Pair<QuonfigContext, String>) =
        ContextRoutingClient().apply { users.forEach { (ctx, who) -> route(ctx, who) } }

    @Test
    fun updateContextReturnsOnlyAfterTheNewContextsFetchApplies() =
        runTest {
            val mock = routed(alice to "alice", bob to "bob")
            val persistence = InMemoryPersistence()
            val q = makeTestClient(mock, alice, persistence)
            assertEquals("alice", q.who())

            mock.delay("bob", 2.seconds)
            val start = currentTime
            q.updateContext(bob)
            assertTrue("waited for bob's fetch", currentTime - start >= 2_000)
            assertEquals("bob's values are served when updateContext returns", "bob", q.who())
            assertEquals("bob", persistence.who(bob))
            assertEquals(QuonfigConfigSource.NETWORK, q.source)
            assertEquals(fp(bob), fp(q.context))
            q.shutdown()
        }

    @Test
    fun aHungFetchForTheOldContextDoesNotHoldTheSwitch() =
        runTest {
            val mock = routed(alice to "alice", bob to "bob")
            val persistence = InMemoryPersistence()
            val q = makeTestClient(mock, alice, persistence)
            assertEquals("alice", q.who())

            // alice's poll hangs and is never released.
            mock.hold("alice")
            val poll = async { q.refreshForTesting() }
            runCurrent()
            assertEquals("alice's poll is in flight", 2, mock.requestsFor("alice"))

            q.updateContext(bob)
            assertEquals("bob's switch and fetch completed without waiting for alice", "bob", q.who())
            assertEquals("bob", persistence.who(bob))
            assertEquals("alice's own entry still holds alice", "alice", persistence.who(alice))
            runCurrent()
            assertTrue("the stale alice poll was abandoned", poll.isCompleted)
            assertFalse("alice's stale response never landed", mock.completed.count { it == "alice" } > 1)
            q.shutdown()
        }

    @Test
    fun updateContextDuringInFlightPollDiscardsTheStaleResult() =
        runTest {
            val mock = routed(alice to "alice", bob to "bob")
            val persistence = InMemoryPersistence()
            val q = makeTestClient(mock, alice, persistence)

            val gate = mock.hold("alice")
            val poll = async { q.refreshForTesting() }
            runCurrent()
            q.updateContext(bob)
            gate.complete(Unit)
            poll.await()
            runCurrent()
            assertEquals("bob", q.who())
            assertEquals("bob", persistence.who(bob))
            assertEquals("alice", persistence.who(alice))
            q.shutdown()
        }

    @Test
    fun aGenerationBumpBeforeTheSwitchFetchStartsDoesNotStrandTheSwitch() =
        runTest {
            val mock = routed(alice to "alice", bob to "bob")
            val q = makeTestClient(mock, alice)

            // The switch's fetch is launched in the client scope; a generation bump
            // (here a poller restart, as the auth-failed rearm does) lands before it runs.
            val switchBob = async { q.updateContext(bob) }
            val bump = async { q.poller.start(60.seconds) }
            runCurrent()
            bump.await()
            assertTrue("bob's switch settled without waiting for a later poll", switchBob.isCompleted)
            assertEquals("bob", q.who())
            q.shutdown()
        }

    @Test
    fun aSupersededSwitchReturnsWhenTheNextSwitchReplacesIt() =
        runTest {
            val mock = routed(alice to "alice", bob to "bob", carol to "carol")
            val persistence = InMemoryPersistence()
            persistence.save(ContextRoutingClient.whoEnvelope("carol-cached", 10), envKey, fp(carol))
            val q = makeTestClient(mock, alice, persistence)

            // bob's refetch hangs (a slow login fetch).
            mock.hold("bob")
            val switchBob = async { q.updateContext(bob) }
            runCurrent()
            assertTrue("bob's refetch is in flight", mock.requestsFor("bob") == 1)
            assertFalse("bob's switch waits for its fetch", switchBob.isCompleted)

            // A second switch (a logout to carol) takes effect at once.
            val carolGate = mock.hold("carol")
            val switchCarol = async { q.updateContext(carol) }
            runCurrent()
            assertEquals("carol-cached", q.who())
            assertEquals(fp(carol), fp(q.context))
            assertTrue("bob's call returns once carol supersedes it, not when bob's fetch lands", switchBob.isCompleted)
            switchBob.await()
            assertFalse("carol's call waits for carol's own fetch", switchCarol.isCompleted)

            carolGate.complete(Unit)
            switchCarol.await()
            assertEquals("carol", q.who())
            assertEquals("carol", persistence.who(carol))
            assertNull("bob's abandoned fetch persisted nothing", persistence.who(bob))
            q.shutdown()
        }

    @Test
    fun sameContextUpdateContextRefetchesAndKeepsValues() =
        runTest {
            val mock = routed(alice to "alice")
            val q = makeTestClient(mock, alice, persistence = null)
            assertEquals("alice", q.who())

            val gate = mock.hold("alice")
            val reidentify = async { q.updateContext(alice) }
            runCurrent()
            assertEquals("the same-context refetch is in flight", 2, mock.requestsFor("alice"))
            assertEquals("re-identifying keeps the current values, no flash of defaults", "alice", q.who())
            assertFalse("it waits for the refetch", reidentify.isCompleted)
            gate.complete(Unit)
            reidentify.await()
            assertEquals("alice", q.who())
            q.shutdown()
        }

    @Test
    fun initFetchLandingAfterUpdateContextIsDiscarded() =
        runTest {
            val mock = routed(alice to "alice", bob to "bob")
            val persistence = InMemoryPersistence()
            val gate = mock.hold("alice")
            val q = makeTestClient(mock, alice, persistence, mode = OnInitFailure.CONTINUE, initTimeout = 50.milliseconds)
            assertEquals("default", q.who())

            q.updateContext(bob)
            assertEquals("bob", q.who())

            gate.complete(Unit)
            runCurrent()
            assertTrue(mock.completed.contains("alice"))
            assertEquals("the stale init fetch for alice must not overwrite bob", "bob", q.who())
            assertEquals("bob", persistence.who(bob))
            q.shutdown()
        }

    @Test
    fun offlineSwitchToAContextCachedAtAnOlderGenerationServesItsCache() =
        runTest {
            val mock = routed(alice to "alice", bob to "bob")
            val persistence = InMemoryPersistence()
            persistence.save(ContextRoutingClient.whoEnvelope("bob-cached", 5), envKey, fp(bob))
            val q = makeTestClient(mock, alice, persistence)
            assertEquals("alice", q.who())

            mock.offline = true
            q.updateContext(bob)
            assertEquals("a failed fetch returns normally and keeps bob's cache", "bob-cached", q.who())
            assertEquals(QuonfigConfigSource.CACHE, q.source)
            q.shutdown()
        }

    @Test
    fun offlineSwitchToAnUnseenContextServesDefaults() =
        runTest {
            val mock = routed(alice to "alice", carol to "carol")
            val persistence = InMemoryPersistence()
            val q = makeTestClient(mock, alice, persistence)

            mock.offline = true
            q.updateContext(carol)
            assertTrue(q.isReady)
            assertEquals("never alice's values: the caller's default", "default", q.who())
            assertEquals(QuonfigConfigSource.DEFAULTS, q.source)
            assertNull(persistence.who(carol))
            q.shutdown()
        }

    @Test
    fun fiftyRapidSwitchesEndOnTheLastContextAndPersistNothingUnderTheWrongKey() =
        runTest {
            val users = (0 until 50).map { user("u$it") }
            val mock = routed(alice to "alice", *users.mapIndexed { i, u -> u to "u$i" }.toTypedArray())
            users.indices.forEach { mock.delay("u$it", 100.milliseconds) }
            val persistence = InMemoryPersistence()
            val q = makeTestClient(mock, alice, persistence)

            val calls = users.map { u -> async { q.updateContext(u) } }
            calls.forEach { it.await() }
            assertEquals("u49", q.who())
            assertEquals(fp(users.last()), fp(q.context))
            users.forEachIndexed { i, u ->
                val saved = persistence.who(u)
                if (saved != null) assertEquals("entry for u$i holds u$i's values", "u$i", saved)
            }
            assertEquals("u49", persistence.who(users.last()))
            q.shutdown()
        }

    @Test
    fun updateContextAfterShutdownThrows() =
        runTest {
            val q = makeTestClient(routed(alice to "alice"), alice)
            q.shutdown()
            try {
                q.updateContext(bob)
                fail("expected IllegalStateException")
            } catch (e: IllegalStateException) {
                // expected
            }
            assertEquals("the context did not change", fp(alice), fp(q.context))
        }

    @Test
    fun shutdownDuringAPendingSwitchEndsTheWaitWithAnError() =
        runTest {
            val mock = routed(alice to "alice", bob to "bob")
            val q = makeTestClient(mock, alice)
            mock.hold("bob")
            val switch = async { runCatching { q.updateContext(bob) } }
            runCurrent()
            assertFalse(switch.isCompleted)
            q.shutdown()
            val result = switch.await()
            assertTrue("shutdown ends the wait with IllegalStateException", result.exceptionOrNull() is IllegalStateException)
        }
}
