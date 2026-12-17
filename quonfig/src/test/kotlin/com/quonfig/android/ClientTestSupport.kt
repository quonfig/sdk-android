package com.quonfig.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import java.net.ConnectException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration

/**
 * Answers each eval request with a one-flag envelope `who = <user key>` at a
 * per-user generation, routed by the encoded context in the URL (sdk-swift
 * `ContextSwitchTests.ContextMockClient`). A user's responses can be held on a
 * gate or delayed, and the whole transport can go offline.
 */
internal class ContextRoutingClient : HttpClient {
    private class Route(
        val who: String,
        val generation: Long,
    )

    private val routes = ConcurrentHashMap<String, Route>()
    private val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val delays = ConcurrentHashMap<String, Duration>()
    val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val completed: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Volatile var offline: Boolean = false

    fun route(
        ctx: QuonfigContext,
        who: String,
        generation: Long = 10,
    ) {
        routes[ctx.encodedPathSegment()] = Route(who, generation)
    }

    /** Hold every response for [who] until the returned gate completes. */
    fun hold(who: String): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { gates[who] = it }

    /** Answer [who] only after [after] (virtual time). */
    fun delay(
        who: String,
        after: Duration,
    ) {
        delays[who] = after
    }

    fun requestsFor(who: String): Int = synchronized(requests) { requests.count { it == who } }

    override suspend fun execute(request: HttpRequest): HttpResponse {
        val path = request.url.substringBefore('?')
        val route = routes.entries.firstOrNull { path.endsWith("/" + it.key) }?.value
        val who = route?.who ?: "unknown"
        requests.add(who)
        if (offline) throw ConnectException("offline")
        gates[who]?.await()
        delays[who]?.let { delay(it) }
        completed.add(who)
        return HttpResponse(200, emptyMap(), whoBody(who, route?.generation ?: 0).toByteArray())
    }

    companion object {
        fun whoBody(
            who: String,
            generation: Long,
        ): String =
            """{"evaluations":{"who":{"value":{"type":"string","value":"$who"},"configId":"cfg-who",""" +
                """"configType":"config","valueType":"string","reason":"STATIC"}},""" +
                """"meta":{"version":"gen-$generation","environment":"production","generation":$generation}}"""

        fun whoEnvelope(
            who: String,
            generation: Long,
        ): EvalEnvelope = EnvelopeDecoder.decode(whoBody(who, generation)).envelope
    }
}

/** Runs each callback on the calling thread, recording how many it ran. */
internal class DirectExecutor : Executor {
    @Volatile var runs: Int = 0

    override fun execute(command: Runnable) {
        runs++
        command.run()
    }
}

/** Queues callbacks until [drain], standing in for the main looper. */
internal class QueueExecutor : Executor {
    private val queue = Collections.synchronizedList(mutableListOf<Runnable>())

    val size: Int get() = queue.size

    override fun execute(command: Runnable) {
        queue.add(command)
    }

    fun drain() {
        while (true) {
            val next = synchronized(queue) { if (queue.isEmpty()) null else queue.removeAt(0) } ?: return
            next.run()
        }
    }
}

internal fun user(key: String): QuonfigContext = QuonfigContext.Builder().put("user", "key", key).build()

internal const val TEST_SDK_KEY = "qf_pk_test_secret"
internal const val TEST_PRIMARY = "https://primary.quonfig.com"

internal fun testOptions(logs: QuonfigLogSink? = CapturingLogSink()): QuonfigOptions =
    QuonfigOptions
        .Builder(TEST_SDK_KEY)
        .apiUrls(listOf(TEST_PRIMARY))
        .pollInterval(Duration.ZERO)
        .logSink(logs)
        .build()

/** A client on the test scheduler: polling off, callbacks on [executor], cache I/O on the test scheduler. */
internal suspend fun TestScope.makeTestClient(
    client: HttpClient,
    context: QuonfigContext,
    persistence: PersistenceStore? = InMemoryPersistence(),
    mode: OnInitFailure = OnInitFailure.FAIL,
    initTimeout: Duration = Quonfig.DEFAULT_INIT_TIMEOUT,
    executor: Executor = DirectExecutor(),
    logs: QuonfigLogSink = CapturingLogSink(),
    telemetry: TelemetryReporter? = null,
    lifecycle: LifecycleProvider? = null,
): Quonfig {
    val loader = Loader(TEST_SDK_KEY, context, listOf(TEST_PRIMARY), client = client, userAgent = "test", logSink = logs)
    return Quonfig.make(
        options = testOptions(logs),
        context = context,
        loader = loader,
        persistence = persistence,
        onInitFailure = mode,
        initTimeout = initTimeout,
        now = { testScheduler.currentTime },
        coroutineContext = backgroundScope.coroutineContext,
        ioContext = EmptyCoroutineContext,
        callbackExecutor = executor,
        telemetry = telemetry,
        lifecycle = lifecycle,
    )
}
