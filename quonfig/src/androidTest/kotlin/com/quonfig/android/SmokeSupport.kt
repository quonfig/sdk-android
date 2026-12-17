package com.quonfig.android

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal val targetContext: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

/** The SDK's directory under `noBackupFilesDir` (cache and telemetry queue). */
internal fun sdkDir(): File = File(targetContext.noBackupFilesDir, FilePersistenceStore.ROOT_DIRECTORY)

internal fun smokeEnvelope(
    generation: Long,
    flagOn: Boolean = true,
    greeting: String = "hello",
): String =
    """{"evaluations":{""" +
        """"smoke.flag":{"value":{"type":"bool","value":$flagOn},""" +
        """"configId":"c1","configType":"feature_flag","valueType":"bool","reason":"STATIC"},""" +
        """"smoke.greeting":{"value":{"type":"string","value":"$greeting"},""" +
        """"configId":"c2","configType":"config","valueType":"string","reason":"STATIC"}""" +
        """},"meta":{"version":"v$generation","environment":"production","generation":$generation}}"""

internal fun smokeContext(userKey: String = "smoke-user"): QuonfigContext =
    QuonfigContext
        .Builder()
        .put("user", "key", userKey)
        .build()

/**
 * MockWebServer in the instrumentation process (plan section 11, job 1): it
 * serves [envelope] for every eval GET and accepts every telemetry POST.
 * Requests are recorded per kind so tests can wait for one.
 */
internal class FixtureServer(
    @Volatile var envelope: String,
) : AutoCloseable {
    val server = MockWebServer()
    val evalRequests = LinkedBlockingQueue<RecordedRequest>()
    val telemetryRequests = LinkedBlockingQueue<RecordedRequest>()

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        request.method == "GET" && path.startsWith("/api/v2/configs/eval-with-context/") -> {
                            evalRequests.add(request)
                            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(envelope)
                        }
                        request.method == "POST" && path.startsWith("/api/v1/telemetry") -> {
                            telemetryRequests.add(request)
                            MockResponse().setResponseCode(200)
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
        // Plain HTTP to localhost: allowed only by the androidTest network security config.
        server.start()
    }

    val baseUrl: String get() = server.url("/").toString().trimEnd('/')

    fun options(sdkKey: String): QuonfigOptions =
        QuonfigOptions
            .Builder(sdkKey)
            .apiUrls(listOf(baseUrl))
            .telemetryUrl(baseUrl)
            .build()

    override fun close() = server.shutdown()
}

internal fun <T> LinkedBlockingQueue<T>.await(
    what: String,
    seconds: Long = 10,
): T = poll(seconds, TimeUnit.SECONDS) ?: throw AssertionError("timed out after ${seconds}s waiting for $what")

/** Polls [condition] until it holds or [timeoutMs] passes. */
internal fun eventually(
    what: String,
    timeoutMs: Long = 10_000,
    condition: () -> Boolean,
) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return
        Thread.sleep(50)
    }
    throw AssertionError("timed out after ${timeoutMs}ms waiting for $what")
}
