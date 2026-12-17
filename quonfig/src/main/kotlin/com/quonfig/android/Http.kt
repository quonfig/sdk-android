package com.quonfig.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.TreeMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** One HTTP request. Header names are matched case-insensitively by the transport. */
internal class HttpRequest(
    val url: String,
    val headers: Map<String, String>,
    val method: String = "GET",
    /** The request body, sent as is with a fixed length. Null sends none. */
    val body: ByteArray? = null,
)

/** One HTTP response. [header] reads case-insensitively (Unleash #6: proxies lowercase headers). */
internal class HttpResponse(
    val status: Int,
    headers: Map<String, List<String>>,
    val body: ByteArray,
) {
    private val headers: Map<String, List<String>> =
        TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER).apply { putAll(headers) }

    fun header(name: String): String? = headers[name]?.firstOrNull()
}

/**
 * The transport seam (sdk-swift `HTTPClient`). Production uses
 * [UrlConnectionHttpClient]; tests inject a scripted fake. A transport error
 * throws; any HTTP status, including 4xx/5xx, returns a response.
 * Cancelling the caller must abort the request.
 */
internal interface HttpClient {
    suspend fun execute(request: HttpRequest): HttpResponse
}

/** The overall per-call limit fired: the leg hung (a slow-drip body escapes connect and read timeouts). */
internal class CallTimeoutException(
    timeout: Duration,
) : InterruptedIOException("call timed out after $timeout")

/**
 * [HttpClient] over `HttpURLConnection` (no OkHttp at runtime, plan section 4).
 *
 * - connect and read timeouts are the connection's own; the overall
 *   [callTimeout] is a coroutine timeout that disconnects the connection
 *   (`HttpURLConnection` has no call timeout, plan section 7).
 * - Cancelling the caller calls `disconnect()`, which aborts a hung leg.
 * - `useCaches = false`: the URL path carries the context (PII), so it must
 *   never reach an installed `HttpResponseCache` (Swift `urlCache = nil`).
 * - The blocking work runs on plain `Dispatchers.IO` (plan section 3).
 */
internal class UrlConnectionHttpClient(
    internal val connectTimeout: Duration = 10.seconds,
    internal val readTimeout: Duration = 10.seconds,
    internal val callTimeout: Duration = 30.seconds,
    private val executor: Executor = Dispatchers.IO.asExecutor(),
) : HttpClient {
    override suspend fun execute(request: HttpRequest): HttpResponse =
        withTimeoutOrNull(callTimeout) { executeCancellable(request) } ?: throw CallTimeoutException(callTimeout)

    private suspend fun executeCancellable(request: HttpRequest): HttpResponse =
        suspendCancellableCoroutine { cont ->
            val conn = URL(request.url).openConnection() as HttpURLConnection
            conn.requestMethod = request.method
            conn.useCaches = false
            // api-delivery never redirects; following one would carry the Basic
            // auth header (the SDK key) to the Location host. A 3xx fails the leg.
            conn.instanceFollowRedirects = false
            conn.connectTimeout = connectTimeout.inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
            conn.readTimeout = readTimeout.inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
            for ((name, value) in request.headers) conn.setRequestProperty(name, value)
            val body = request.body
            if (body != null) {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(body.size)
            }
            val io = executor
            // disconnect() on a connection that has not connected yet does
            // nothing, and the queued disconnect can run before the blocking
            // task. So the task checks this flag before and after connecting.
            val cancelled = AtomicBoolean(false)
            // disconnect() can block on the connection's lock while the reading
            // thread holds it, so it runs off the cancelling thread.
            cont.invokeOnCancellation {
                cancelled.set(true)
                io.execute { disconnectQuietly(conn) }
            }
            io.execute {
                // A resume after cancellation is ignored by the continuation.
                try {
                    if (cancelled.get()) return@execute
                    // connect() opens the socket only; the request goes out on responseCode.
                    conn.connect()
                    if (cancelled.get()) {
                        disconnectQuietly(conn)
                        return@execute
                    }
                    if (body != null) conn.outputStream.use { it.write(body) }
                    cont.resume(perform(conn))
                } catch (e: Throwable) {
                    disconnectQuietly(conn)
                    cont.resumeWithException(e)
                }
            }
        }

    private fun perform(conn: HttpURLConnection): HttpResponse {
        val status = conn.responseCode
        val stream =
            if (status >= 400) {
                conn.errorStream
            } else {
                try {
                    conn.inputStream
                } catch (e: IOException) {
                    conn.errorStream
                }
            }
        // Reading the body to the end and closing it lets the connection be reused.
        val body = stream?.use { it.readBytes() } ?: ByteArray(0)
        val headers = HashMap<String, List<String>>()
        for ((name, values) in conn.headerFields) {
            if (name != null) headers[name] = values
        }
        return HttpResponse(status, headers, body)
    }

    private fun disconnectQuietly(conn: HttpURLConnection) {
        try {
            conn.disconnect()
        } catch (e: Exception) {
            // Best effort: the leg is already abandoned.
        }
    }
}
