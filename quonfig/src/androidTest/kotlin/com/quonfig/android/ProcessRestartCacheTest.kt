package com.quonfig.android

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * Process restart reads the persisted cache (plan section 11). AndroidX Test
 * Orchestrator runs each test in its own process with `clearPackageData=false`,
 * so [a_fetchAndPersist] writes the cache and [b_freshProcessServesTheCacheWithTheNetworkDown]
 * reads it in a new process. The pid check proves the restart is real: run
 * without the Orchestrator, test b fails.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ProcessRestartCacheTest {
    private val marker: File get() = File(targetContext.filesDir, "process-restart-marker.json")

    @Test
    fun a_fetchAndPersist() {
        sdkDir().deleteRecursively()
        marker.delete()
        FixtureServer(smokeEnvelope(generation = 7, greeting = "from-the-network")).use { server ->
            val client =
                runBlocking {
                    Quonfig.initialize(
                        targetContext,
                        quonfigContext = smokeContext(RESTART_USER),
                        options = server.options(SDK_KEY),
                    )
                }
            try {
                assertEquals(QuonfigConfigSource.NETWORK, client.source)
                assertEquals("from-the-network", client.string("smoke.greeting", "default"))
                eventually("the cache record") {
                    File(sdkDir(), "cache").listFiles { f -> f.name.endsWith(".json") }?.isNotEmpty() == true
                }
            } finally {
                runBlocking { client.shutdown() }
            }
        }
        marker.writeText(JSONObject().put("pid", Process.myPid()).toString())
    }

    @Test
    fun b_freshProcessServesTheCacheWithTheNetworkDown() {
        assertTrue("test a did not run first, or package data was cleared between tests", marker.isFile)
        val writerPid = JSONObject(marker.readText()).getInt("pid")
        assertNotEquals("expected a fresh process (Test Orchestrator)", writerPid, Process.myPid())

        // The network is down: nothing listens on this port any more.
        val dead = MockWebServer().apply { start() }
        val deadUrl = dead.url("/").toString().trimEnd('/')
        dead.shutdown()

        val options =
            QuonfigOptions
                .Builder(SDK_KEY)
                .apiUrls(listOf(deadUrl))
                .telemetryUrl(deadUrl)
                .collectEvaluationSummaries(false)
                .build()
        val client =
            runBlocking {
                Quonfig.initialize(
                    targetContext,
                    quonfigContext = smokeContext(RESTART_USER),
                    options = options,
                    onInitFailure = OnInitFailure.FAIL,
                    initTimeout = 3.seconds,
                )
            }
        try {
            assertEquals(QuonfigConfigSource.CACHE, client.source)
            assertTrue(client.isReady)
            assertEquals("from-the-network", client.string("smoke.greeting", "default"))
            assertTrue(client.isEnabled("smoke.flag"))
        } finally {
            runBlocking { client.shutdown() }
            marker.delete()
        }
    }

    private companion object {
        const val SDK_KEY = "qf_pk_smoke_restart"
        const val RESTART_USER = "restart-user"
    }
}
