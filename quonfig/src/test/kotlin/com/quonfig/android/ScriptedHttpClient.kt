package com.quonfig.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import java.net.URI
import java.util.Collections
import kotlin.time.Duration

/**
 * A scripted [HttpClient] for the timing-sensitive loader suites (hedge,
 * failover, ordering), driven by `kotlinx-coroutines-test` virtual time. Steps
 * are keyed by the first label of the request host (`primary`, `secondary`,
 * ...); each call takes the next step, and the last step repeats.
 */
internal class ScriptedHttpClient(
    steps: Map<String, List<Step>>,
    private val clock: () -> Long = { 0L },
) : HttpClient {
    sealed class Step {
        data class Respond(
            val status: Int,
            val body: String = "",
            val headers: Map<String, String> = emptyMap(),
            val after: Duration = Duration.ZERO,
        ) : Step()

        data class Fail(
            val error: Exception,
            val after: Duration = Duration.ZERO,
        ) : Step()

        /** Accept the request and never answer (a hung leg); only cancellation ends it. */
        object Hang : Step()
    }

    data class Call(
        val leg: String,
        val request: HttpRequest,
        val startedAtMs: Long,
    )

    private val queues = steps.mapValues { it.value.toMutableList() }.toMutableMap()
    val calls: MutableList<Call> = Collections.synchronizedList(mutableListOf())
    val cancelled: MutableList<String> = Collections.synchronizedList(mutableListOf())

    fun callsTo(leg: String): List<Call> = synchronized(calls) { calls.filter { it.leg == leg } }

    override suspend fun execute(request: HttpRequest): HttpResponse {
        val leg = URI(request.url).host.substringBefore('.')
        calls.add(Call(leg, request, clock()))
        val step =
            synchronized(queues) {
                val q = queues[leg] ?: error("no script for leg $leg")
                if (q.size > 1) q.removeAt(0) else q.first()
            }
        try {
            return when (step) {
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
        } catch (e: CancellationException) {
            cancelled.add(leg)
            throw e
        }
    }
}

/** A one-flag `eval-with-context` body stamped at [generation] with `feature = value`. */
internal fun envelopeBody(
    generation: Long,
    value: Boolean = true,
): String =
    """{"evaluations":{"feature":{"value":{"type":"bool","value":$value},""" +
        """"configId":"cfg","configType":"feature_flag","valueType":"bool","reason":"STATIC"}},""" +
        """"meta":{"version":"gen-$generation","environment":"production","generation":$generation}}"""

internal fun sampleContext(): QuonfigContext =
    QuonfigContext
        .Builder()
        .put("user", "key", "u_123")
        .put("user", "email", "a@b.com")
        .build()
