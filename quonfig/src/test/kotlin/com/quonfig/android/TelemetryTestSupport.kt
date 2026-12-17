package com.quonfig.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The scriptable telemetry endpoint of the transport contract
 * (`integration-test-data/chaos/telemetry-transport-contract.md`, "How to set
 * up the test fixture"). Each POST takes the next scripted step; when the
 * script runs out, [fallback] answers. Every POST that reaches it is recorded,
 * including ones that hang and are aborted.
 */
internal class TelemetryStub : HttpClient {
    sealed class Step {
        data class Status(
            val code: Int,
            val retryAfter: String? = null,
            val body: String = "",
        ) : Step()

        /** Accept the request and never answer; only cancellation (the deadline) ends it. */
        object Hang : Step()

        /** Answer with the status the test completes [release] with. */
        class Gate(
            val release: CompletableDeferred<Int>,
        ) : Step()

        class Fail(
            val error: Exception,
        ) : Step()
    }

    private val script = ArrayDeque<Step>()

    @Volatile var fallback: Step = Step.Status(200)

    val requests: MutableList<HttpRequest> = Collections.synchronizedList(mutableListOf())

    fun script(vararg steps: Step) {
        synchronized(script) { script.addAll(steps) }
    }

    /** Drop the script and answer every further POST with [step]. */
    fun always(step: Step) {
        synchronized(script) { script.clear() }
        fallback = step
    }

    /** `post_count`. */
    val postCount: Int get() = requests.size

    /** `body(i)` as text. */
    fun body(i: Int): String = String(requests[i].body!!, Charsets.UTF_8)

    /** sha256 of `body(i)`'s raw bytes. */
    fun sha(i: Int): String = sha256Hex(requests[i].body!!)

    override suspend fun execute(request: HttpRequest): HttpResponse {
        requests.add(request)
        val step = synchronized(script) { script.removeFirstOrNull() ?: fallback }
        return when (step) {
            is Step.Status -> {
                val headers = if (step.retryAfter != null) mapOf("Retry-After" to listOf(step.retryAfter)) else emptyMap()
                HttpResponse(step.code, headers, step.body.toByteArray())
            }
            Step.Hang -> awaitCancellation()
            is Step.Gate -> HttpResponse(step.release.await(), emptyMap(), ByteArray(0))
            is Step.Fail -> throw step.error
        }
    }
}

internal const val TEST_TELEMETRY_POST_URL = "https://telemetry.quonfig.com/api/v1/telemetry/"

/** Sets of flags `<set>-<i>` (all bool true, feature_flag) for recording distinct evaluations. */
internal fun flagSetEvaluations(
    sets: List<String>,
    perSet: Int = 40,
): Map<String, Evaluation> =
    sets
        .flatMap { s -> (0 until perSet).map { "$s-$it" } }
        .associateWith { eval("bool", JsonValue.Bool(true), configId = "cfg-$it", configType = "feature_flag") }

internal val DEFAULT_SETS: List<String> = listOf("A", "B", "C", "D", "E1", "E2", "E3", "E4", "E5", "E6", "E7", "E8", "K", "S1", "S2", "S3")

/**
 * A reporter on the test scheduler: its clock is virtual time, its queue is a
 * real on-disk queue in [dir], and evaluations are recorded through a [Store]
 * read path (`isEnabled`), as the SDK records them.
 */
internal class TelemetryFixture(
    val reporter: TelemetryReporter,
    val stub: TelemetryStub,
    val logs: CapturingLogSink,
    val store: Store,
    val dir: File,
) {
    /** Record one exposure for each of the first [n] flags of [set]. */
    fun record(
        set: String,
        n: Int = 3,
    ) {
        repeat(n) { store.isEnabled("$set-$it") }
    }

    val retainedCount: Int get() = reporter.retainedCount
    val retainedBytes: Int get() = reporter.retainedBytes

    fun logCount(
        level: QuonfigLogLevel,
        substring: String = "",
    ): Int = logs.count(level, substring)

    fun filesOnDisk(): Int = dir.walkTopDown().count { it.isFile && it.name.endsWith(".json") }
}

internal fun TestScope.telemetryFixture(
    dir: File,
    policy: TelemetryPolicy = TelemetryPolicy(),
    stub: TelemetryStub = TelemetryStub(),
    instanceHash: String = "test-instance",
    startLoop: Boolean = true,
    processTag: String = TelemetryReporter.DEFAULT_PROCESS_TAG,
): TelemetryFixture {
    val logs = CapturingLogSink()
    val reporter =
        TelemetryReporter(
            postUrl = TEST_TELEMETRY_POST_URL,
            sdkKey = TEST_SDK_KEY,
            userAgent = "test-agent",
            client = stub,
            instanceHash = instanceHash,
            clientVersion = "0.1.0",
            policy = policy,
            queueStore = FileTelemetryQueueStore(dir),
            logSink = logs,
            processTag = processTag,
            now = { testScheduler.currentTime },
        )
    val store = storeWith(flagSetEvaluations(DEFAULT_SETS))
    store.exposureRecorder = reporter::record
    if (startLoop) reporter.start(backgroundScope, EmptyCoroutineContext)
    return TelemetryFixture(reporter, stub, logs, store, dir)
}

/** `advance(ms)`: move virtual time forward, running every tick and timeout that falls due. */
internal fun TestScope.advance(ms: Long) {
    testScheduler.advanceTimeBy(ms)
    testScheduler.runCurrent()
}

internal fun sha256Of(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") {
        "%02x".format(it)
    }
