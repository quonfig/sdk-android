package com.quonfig.android

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * The 5-probe contract (`test/HANDOFF.md`) against staging, run only by the
 * nightly `staging-smoke.yaml` (plan section 11, job 2), which passes the
 * staging frontend key as the instrumentation argument `quonfigStagingSdkKey`.
 * Without that argument (every PR run) the test is skipped. The nightly also
 * passes `quonfigStagingRequired=true`, so there a missing key fails the test
 * instead of skipping it. Probe 5 (log level) is PEND, as in sdk-swift.
 */
@RunWith(AndroidJUnit4::class)
class StagingProbeTest {
    @Test
    fun fiveProbeContractAgainstStaging() {
        val sdkKey = InstrumentationRegistry.getArguments().getString(KEY_ARGUMENT).orEmpty()
        val required = InstrumentationRegistry.getArguments().getString(REQUIRED_ARGUMENT) == "true"
        if (required) {
            assertTrue("$REQUIRED_ARGUMENT=true but no $KEY_ARGUMENT instrumentation argument reached the test", sdkKey.isNotBlank())
        }
        assumeTrue("no $KEY_ARGUMENT instrumentation argument: staging probes skipped", sdkKey.isNotBlank())
        val domain = InstrumentationRegistry.getArguments().getString(DOMAIN_ARGUMENT) ?: "quonfig-staging.com"

        val options =
            QuonfigOptions
                .Builder(sdkKey)
                .domain(domain)
                .build()
        val client =
            runBlocking {
                Quonfig.initialize(targetContext, quonfigContext = probeContext("beta"), options = options, initTimeout = 15.seconds)
            }
        try {
            assertEquals(QuonfigConfigSource.NETWORK, client.source)
            // 1: feature flag
            assertTrue("flag.smoke", client.isEnabled("flag.smoke"))
            // 2a / 2b: string and int configs
            assertEquals("config.string", "hello-from-prod-testing", client.string("config.string", "<missing>"))
            assertEquals("config.int", 42L, client.int("config.int", -1))
            // 3: structured JSON
            val json = client.json("config.json") as? Map<*, *>
            val nested = json?.get("nested") as? Map<*, *>
            assertEquals("config.json .nested.enabled", true, nested?.get("enabled"))
            // 4: segment, MATCH then MISS
            assertTrue("flag.segmented (MATCH)", client.isEnabled("flag.segmented"))
            runBlocking { client.updateContext(probeContext("free")) }
            assertFalse("flag.segmented (MISS)", client.isEnabled("flag.segmented"))
            // 5: log level, PEND (no native Android logging adapter in v1, as in sdk-swift).
            Log.i("QuonfigStaging", "probe 5 (log level): PEND")
        } finally {
            runBlocking { client.shutdown() }
        }
    }

    private fun probeContext(group: String): QuonfigContext =
        QuonfigContext
            .Builder()
            .put("user", "key", "smoke-user-$group")
            .put("user", "group", group)
            .put("user", "email", "$group@quonfig.test")
            .put("device", "key", "smoke-device-1")
            .put("device", "platform", "android")
            .build()

    private companion object {
        const val KEY_ARGUMENT = "quonfigStagingSdkKey"
        const val REQUIRED_ARGUMENT = "quonfigStagingRequired"
        const val DOMAIN_ARGUMENT = "quonfigStagingDomain"
    }
}
