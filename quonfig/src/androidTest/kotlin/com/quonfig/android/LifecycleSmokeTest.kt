package com.quonfig.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The SDK on a real device (plan section 11, emulator job 1): init over
 * `HttpURLConnection` to an in-process MockWebServer, the cache under the real
 * `noBackupFilesDir`, and the real `ProcessLifecycleOwner` driven by an Activity.
 */
@RunWith(AndroidJUnit4::class)
class LifecycleSmokeTest {
    private lateinit var server: FixtureServer

    @Before
    fun setUp() {
        sdkDir().deleteRecursively()
        server = FixtureServer(smokeEnvelope(generation = 1, greeting = "hello"))
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun initGettersCacheBackgroundFlushAndForegroundRefresh() {
        val log = RecordingLogSink()
        // ActivityScenario.moveToState(CREATED) stops the Activity by starting an
        // empty one of the same app on top, so the process stays STARTED. Closing
        // the scenario (no Activity left) is what really backgrounds the process.
        var scenario = ActivityScenario.launch(SmokeActivity::class.java)
        try {
            eventually("process lifecycle STARTED") { processState().isAtLeast(Lifecycle.State.STARTED) }

            val options =
                QuonfigOptions
                    .Builder("qf_pk_smoke_lifecycle")
                    .apiUrls(listOf(server.baseUrl))
                    .telemetryUrl(server.baseUrl)
                    .logSink(log)
                    .build()
            val client = runBlocking { Quonfig.initialize(targetContext, quonfigContext = smokeContext(), options = options) }
            try {
                // Init and the getters.
                assertTrue(client.isReady)
                assertEquals(QuonfigConfigSource.NETWORK, client.source)
                assertTrue(client.isEnabled("smoke.flag"))
                assertEquals("hello", client.string("smoke.greeting", "default"))
                val first = server.evalRequests.await("the init fetch")
                assertTrue(first.getHeader("Authorization").orEmpty().isNotEmpty())

                // The last-known-good cache lands in real files under noBackupFilesDir.
                val cacheDir = File(sdkDir(), "cache")
                eventually("a cache record under ${cacheDir.path}") {
                    cacheDir.listFiles { f -> f.name.endsWith(".json") }?.isNotEmpty() == true
                }
                assertTrue(File(sdkDir(), "index.json").isFile)

                // Background: ProcessLifecycleOwner's ON_STOP (about 700ms after the
                // last Activity stops) flushes the exposure counts to telemetry.
                scenario.close()
                val post = server.telemetryRequests.await("the background telemetry flush", seconds = 15)
                val body = post.body.readUtf8()
                assertTrue("telemetry body names the flag: $body", body.contains("smoke.flag"))
                assertEquals(Lifecycle.State.CREATED, processState())

                // Foreground again: an immediate refresh picks up the new config.
                server.envelope = smokeEnvelope(generation = 2, greeting = "again")
                server.evalRequests.clear()
                scenario = ActivityScenario.launch(SmokeActivity::class.java)
                server.evalRequests.await("the foreground refresh", seconds = 15)
                eventually("the refreshed value") { client.string("smoke.greeting", "default") == "again" }

                assertFalse(
                    "the lifecycle observer was registered",
                    log.any(QuonfigLogLevel.WARN, "process lifecycle has not started"),
                )
            } finally {
                runBlocking { client.shutdown() }
            }
        } finally {
            scenario.close()
        }
    }

    private fun processState(): Lifecycle.State {
        var state = Lifecycle.State.INITIALIZED
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            state = ProcessLifecycleOwner.get().lifecycle.currentState
        }
        return state
    }
}
