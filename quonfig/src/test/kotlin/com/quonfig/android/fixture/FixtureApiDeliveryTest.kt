package com.quonfig.android.fixture

import com.quonfig.android.CapturingLogSink
import com.quonfig.android.Loader
import com.quonfig.android.OnInitFailure
import com.quonfig.android.Quonfig
import com.quonfig.android.QuonfigConfigSource
import com.quonfig.android.QuonfigContext
import com.quonfig.android.QuonfigInitException
import com.quonfig.android.QuonfigLogLevel
import com.quonfig.android.QuonfigOptions
import com.quonfig.android.Store
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.util.concurrent.Executor
import kotlin.time.Duration.Companion.seconds

/**
 * The SDK against real api-delivery in fixture mode (plan section 11, CI job
 * `Fixture api-delivery (JVM)`): the Kotlin loader and init over real
 * `HttpURLConnection`, a frontend key, ETag/304, the frontend omission of
 * `provided` (ENV_VAR) configs, the auth class for a bad key, and the ITD chaos
 * scenarios f01-f04 and o01-o05 with a [FaultProxy] in place of toxiproxy.
 *
 * Runs only with `-PfixtureRun=1` (and `-PapiDeliveryDir`, optional
 * `-PapiDeliveryBin`); every other run skips it.
 */
class FixtureApiDeliveryTest {
    companion object {
        private const val FRONTEND_KEY = "test-frontend-key"
        private val started = mutableListOf<AutoCloseable>()

        /** One upstream at generation 0 for the contract tests, started once. */
        private lateinit var shared: FixtureUpstream

        @BeforeClass
        @JvmStatic
        fun startShared() {
            assumeTrue("fixture api-delivery suite runs with -PfixtureRun=1", FixtureUpstream.enabled)
            shared = FixtureUpstream.start().also { started += it }
        }

        @AfterClass
        @JvmStatic
        fun stopAll() {
            started.asReversed().forEach { it.close() }
            started.clear()
        }

        private fun <T : AutoCloseable> T.track(): T = also { started += it }
    }

    private val logs = CapturingLogSink()
    private val direct = Executor { it.run() }

    private fun user(key: String): QuonfigContext =
        QuonfigContext
            .Builder()
            .put("user", "key", key)
            .build()

    private fun options(
        urls: List<String>,
        key: String = FRONTEND_KEY,
    ): QuonfigOptions =
        QuonfigOptions
            .Builder(key)
            .apiUrls(urls)
            .logSink(logs)
            .pollIntervalMillis(0)
            .collectEvaluationSummaries(false)
            .build()

    private fun client(
        urls: List<String>,
        context: QuonfigContext = user("someone"),
        key: String = FRONTEND_KEY,
        onInitFailure: OnInitFailure = OnInitFailure.FAIL,
    ): Quonfig {
        val opts = options(urls, key)
        return runBlocking {
            Quonfig.make(
                options = opts,
                context = context,
                loader = Quonfig.loaderFor(opts, context),
                persistence = null,
                onInitFailure = onInitFailure,
                callbackExecutor = direct,
            )
        }
    }

    private fun Quonfig.close() = runBlocking { shutdown() }

    private fun noInitWarnOrError() {
        val bad = logs.lines.filter { (level, msg) -> level >= QuonfigLogLevel.WARN && msg.contains("[quonfig] init") }
        assertTrue("init logged no WARN/ERROR: $bad", bad.isEmpty())
    }

    // --- contract over the real wire -------------------------------------------------

    @Test
    fun evalWithContextWithAFrontendKey() {
        val michael = client(listOf(shared.url), user("michael"))
        val other = client(listOf(shared.url), user("someone-else"))
        try {
            assertEquals(QuonfigConfigSource.NETWORK, michael.source)
            // feature-flag.integer: user.key in [michael, lauren] -> 5, else 3. The context went over the wire.
            assertEquals(5L, michael.int("feature-flag.integer", -1))
            assertEquals(3L, other.int("feature-flag.integer", -1))
            assertTrue(michael.isEnabled("always.true"))
            assertEquals("test4", michael.string("james.test.key", "default"))
            assertEquals(mapOf("a" to 1L, "b" to "c"), michael.json("test.json"))
        } finally {
            michael.close()
            other.close()
        }
    }

    @Test
    fun etagRevalidationReturnsNotModified() =
        runBlocking {
            val ctx = user("etag-user")
            val loader = Quonfig.loaderFor(options(listOf(shared.url)), ctx)
            val first = loader.load()
            assertFalse(first.notModified)
            val second = loader.load()
            assertTrue("api-delivery answered the If-None-Match with 304", second.notModified)
            assertEquals(first.envelope, second.envelope)
        }

    @Test
    fun frontendKeyNeverSeesProvidedEnvVarConfigs() =
        runBlocking {
            val ctx = user("env-user")
            val frontend =
                Quonfig
                    .loaderFor(options(listOf(shared.url)), ctx)
                    .load()
                    .envelope.evaluations.keys
            val backend =
                Quonfig
                    .loaderFor(options(listOf(shared.url), key = "test-backend-key"), ctx)
                    .load()
                    .envelope.evaluations.keys
            val provided = backend.filter { it.contains("provided") }
            assertTrue("the backend body carries provided configs (fixture sanity): $backend", provided.isNotEmpty())
            assertTrue("frontend body omits every provided config", provided.none { it in frontend })
        }

    @Test
    fun badKeyIsTheAuthClass() {
        try {
            client(listOf(shared.url), key = "qf_pk_not_a_real_key").close()
            fail("init succeeded with a bad key")
        } catch (e: QuonfigInitException.Unauthorized) {
            // expected: the primary answered auth-class and no leg accepted
        }
    }

    // --- failover f01-f04 (ITD chaos/scenarios-failover) -----------------------------

    private class Pair2(
        val primary: FaultProxy,
        val secondary: FaultProxy,
    ) {
        val urls = listOf(primary.url, secondary.url)
    }

    /** One upstream behind both legs, as in the ITD failover topology. */
    private fun failoverRig(): Pair2 = Pair2(FaultProxy(shared.port).track(), FaultProxy(shared.port).track())

    private fun timedInit(urls: List<String>): Pair<Quonfig, Long> {
        val t0 = System.nanoTime()
        val c = client(urls)
        return c to (System.nanoTime() - t0) / 1_000_000
    }

    @Test
    fun f01RefusedPrimaryResolvesOffTheSecondary() {
        val rig = failoverRig()
        rig.primary.refuse()
        val (c, ms) = timedInit(rig.urls)
        try {
            assertTrue(c.isReady)
            assertTrue("ready in ${ms}ms", ms < 4000)
            assertTrue("served by the secondary", rig.secondary.accepted.get() >= 1)
            noInitWarnOrError()
        } finally {
            c.close()
        }
    }

    @Test
    fun f02HungPrimaryDoesNotWaitForTheInitTimeout() {
        val rig = failoverRig()
        rig.primary.hang()
        val (c, ms) = timedInit(rig.urls)
        try {
            assertTrue(c.isReady)
            assertTrue("ready in ${ms}ms (hedge at 2s)", ms in 1500..4000)
            assertTrue(rig.secondary.accepted.get() >= 1)
        } finally {
            c.close()
        }
    }

    @Test
    fun f03SlowPrimaryLosesToTheSecondary() {
        val rig = failoverRig()
        rig.primary.pass(delayMillis = 30_000)
        val (c, ms) = timedInit(rig.urls)
        try {
            assertTrue(c.isReady)
            assertTrue("ready in ${ms}ms", ms < 4000)
            assertTrue(rig.secondary.accepted.get() >= 1)
        } finally {
            c.close()
        }
    }

    @Test
    fun f04KeepsServingAcrossAPrimaryFlap() =
        runBlocking {
            val rig = failoverRig()
            rig.primary.refuse()
            val ctx = user("flap-user")
            val loader = Quonfig.loaderFor(options(rig.urls), ctx)
            val store = Store(logs)
            store.apply(loader.load().envelope)
            assertTrue(store.isReady)
            val primaryBefore = rig.primary.accepted.get()
            // The primary comes back; the next cycle starts at the primary again (no sticky failover).
            rig.primary.pass()
            loader.load().envelope.let(store::apply)
            assertTrue(store.isReady)
            assertTrue("the primary served after it recovered", rig.primary.accepted.get() > primaryBefore)
            assertEquals(3L, store.int("feature-flag.integer", -1, logExposure = false))
        }

    // --- ordering o01-o05 (ITD chaos/scenarios-ordering) -----------------------------

    private class OrderingRig(
        val loader: Loader,
        val store: Store,
        val primary: FaultProxy,
        val secondary: FaultProxy,
    ) {
        var installs = 0

        init {
            store.subscribe { installs++ }
        }

        suspend fun poll(): Boolean = store.apply(loader.loadForCurrentContext().result.envelope)
    }

    private fun orderingRig(
        primaryGen: Int,
        secondaryGen: Int,
    ): OrderingRig {
        val p = FixtureUpstream.start(primaryGen).track()
        val s = FixtureUpstream.start(secondaryGen).track()
        val pp = FaultProxy(p.port).track()
        val sp = FaultProxy(s.port).track()
        val ctx = user("ordering-user")
        return OrderingRig(Quonfig.loaderFor(options(listOf(pp.url, sp.url)), ctx), Store(logs), pp, sp)
    }

    @Test
    fun o01FastPrimaryWinsAndTheSecondaryIsNeverContacted() =
        runBlocking {
            val rig = orderingRig(41, 42)
            repeat(3) { rig.poll() }
            assertEquals(41L, rig.store.heldGeneration)
            assertEquals(1, rig.installs)
            assertEquals("cold standby: zero contact", 0, rig.secondary.accepted.get())
        }

    @Test
    fun o02AnEstablishedClientNeverRegresses() =
        runBlocking {
            val rig = orderingRig(42, 41)
            rig.poll()
            assertEquals(42L, rig.store.heldGeneration)
            rig.primary.refuse()
            repeat(3) { assertFalse(rig.poll()) }
            assertEquals(42L, rig.store.heldGeneration)
            assertTrue("the older secondary answered (keep-alive may reuse one connection)", rig.secondary.accepted.get() >= 1)
        }

    @Test
    fun o03LateNewerPrimaryHealsForward() =
        runBlocking {
            val rig = orderingRig(42, 41)
            rig.primary.pass(delayMillis = 3_000)
            rig.poll()
            assertEquals("a fresh client may seed off the older secondary", 41L, rig.store.heldGeneration)
            rig.primary.pass()
            rig.poll()
            assertEquals(42L, rig.store.heldGeneration)
            rig.poll()
            assertEquals(42L, rig.store.heldGeneration)
        }

    @Test
    fun o04SameGenerationIsANoOp() =
        runBlocking {
            val rig = orderingRig(42, 42)
            rig.primary.pass(delayMillis = 3_000)
            rig.poll()
            rig.primary.refuse()
            repeat(3) { rig.poll() }
            assertEquals(42L, rig.store.heldGeneration)
            assertEquals("only the first install notifies", 1, rig.installs)
        }

    @Test
    fun o05NewerSecondaryHoldsAgainstALateOlderPrimary() =
        runBlocking {
            val rig = orderingRig(41, 42)
            rig.primary.pass(delayMillis = 3_000)
            rig.poll()
            assertEquals(42L, rig.store.heldGeneration)
            rig.primary.pass()
            repeat(2) { assertFalse(rig.poll()) }
            assertEquals(42L, rig.store.heldGeneration)
        }

    @Test
    fun initFailsFastWithEveryLegDown() {
        val rig = failoverRig()
        rig.primary.refuse()
        rig.secondary.refuse()
        val t0 = System.nanoTime()
        try {
            runBlocking {
                val opts = options(rig.urls)
                val ctx = user("down-user")
                Quonfig.make(opts, ctx, Quonfig.loaderFor(opts, ctx), null, initTimeout = 2.seconds, callbackExecutor = direct)
            }.close()
            fail("init succeeded with every leg down")
        } catch (e: QuonfigInitException.Unavailable) {
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 4000)
        }
    }
}
