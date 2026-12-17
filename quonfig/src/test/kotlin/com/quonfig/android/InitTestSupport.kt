package com.quonfig.android

import com.quonfig.android.ScriptedHttpClient.Step
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import org.junit.Assert.fail
import java.net.URI
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

/**
 * An [HttpClient] whose [handler] picks each call's step from the leg
 * (`primary`, `secondary`, ...) and that leg's 1-based call count. The handler
 * can be swapped mid-test (sdk-swift `InitFailureTests.ScriptedClient` /
 * `LegClient`). Steps reuse [ScriptedHttpClient.Step].
 */
internal class HandlerHttpClient(
    @Volatile var handler: (leg: String, n: Int) -> Step,
) : HttpClient {
    private val counts = ConcurrentHashMap<String, Int>()
    val hits: MutableList<String> = Collections.synchronizedList(mutableListOf())

    val count: Int get() = counts.values.sum()

    fun count(leg: String): Int = counts[leg] ?: 0

    override suspend fun execute(request: HttpRequest): HttpResponse {
        val leg = URI(request.url).host.substringBefore('.')
        val n = counts.merge(leg, 1, Int::plus)!!
        hits.add(leg)
        return when (val step = handler(leg, n)) {
            is Step.Respond -> {
                delay(step.after)
                HttpResponse(step.status, step.headers.mapValues { listOf(it.value) }, step.body.toByteArray())
            }
            is Step.Fail -> {
                delay(step.after)
                throw step.error
            }
            Step.Hang -> awaitCancellation()
        }
    }
}

/** In-memory [PersistenceStore] (sdk-swift `InMemoryFallbackStore`). */
internal class InMemoryPersistence : PersistenceStore {
    val entries: MutableMap<String, EvalEnvelope> = ConcurrentHashMap()

    override fun load(
        envKey: String,
        fingerprint: String,
    ): EvalEnvelope? = entries["$envKey|$fingerprint"]

    override fun save(
        envelope: EvalEnvelope,
        envKey: String,
        fingerprint: String,
    ) {
        entries["$envKey|$fingerprint"] = envelope
    }
}

/** Records every wait the poller schedules; [fire] runs the one live timer (sdk-swift `ManualPollScheduler`). */
internal class ManualPollScheduler : PollScheduler {
    class Entry(
        val delay: Duration,
        val repeating: Boolean,
        val handler: suspend () -> Unit,
    ) : PollTimer {
        @Volatile var cancelled = false

        @Volatile var fired = false

        override fun cancel() {
            cancelled = true
        }

        val live: Boolean get() = !cancelled && (repeating || !fired)
    }

    private val entries: MutableList<Entry> = Collections.synchronizedList(mutableListOf())

    override fun schedule(
        after: Duration,
        repeating: Boolean,
        handler: suspend () -> Unit,
    ): PollTimer = Entry(after, repeating, handler).also { entries.add(it) }

    val live: List<Entry> get() = synchronized(entries) { entries.filter { it.live } }

    /** The single live wait as (delay, repeating), or null. */
    val liveWait: Pair<Duration, Boolean>? get() = live.singleOrNull()?.let { it.delay to it.repeating }

    suspend fun fire() {
        val l = live
        if (l.size != 1) fail("expected exactly one live timer, have ${l.size}")
        val e = l.first()
        if (!e.repeating) e.fired = true
        e.handler()
    }
}
