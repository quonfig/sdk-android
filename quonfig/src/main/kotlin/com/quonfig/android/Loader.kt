package com.quonfig.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.net.SocketTimeoutException
import java.net.URI
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Result of a [Loader] fetch. [envelope] always holds the evaluations for the
 * context that was requested: a fresh body on a 200, or the body cached from
 * this URL's previous 200 on a 304/204 (a 304 with no payload would leave the
 * caller serving another context's values). [notModified] says the server
 * confirmed this exact context and version is unchanged.
 */
internal data class LoaderResult(
    val notModified: Boolean,
    val envelope: EvalEnvelope,
)

/** A [LoaderResult] plus the context the request was built for. */
internal data class ContextLoad(
    val context: QuonfigContext,
    val result: LoaderResult,
)

/** One failover leg's outcome: its index in the API URLs and its HTTP status (0 when none came back). */
internal data class LegStatus(
    val index: Int,
    val status: Int,
)

/** Loader errors. Messages carry statuses, hosts and error classes only, never the key or a context URL. */
internal sealed class LoaderException(
    message: String,
) : Exception(message) {
    /** A status other than 2xx, 304 or 204. */
    class HttpStatus(
        val status: Int,
    ) : LoaderException("HTTP $status")

    /** A 304/204 for a URL with no cached payload (we only send If-None-Match when we hold one). */
    class NotModifiedWithoutCache : LoaderException("not modified without a cached payload")

    /** Every API URL failed in one cycle. */
    class AllUrlsFailed(
        message: String,
    ) : LoaderException(message)
}

/**
 * A cycle in which every leg failed, the primary answered auth-class
 * (401/403/404/410) and no leg answered 2xx or 304 (sdk-swift
 * `AuthRejectedError`, auth-failure rule R1). Thrown only by
 * [Loader.loadForCurrentContext]; [Loader.load] rethrows [underlying]. Init
 * treats the key as unauthorized only when [everyLegRejected].
 */
internal class AuthRejectedException(
    /** The primary leg's status. */
    val status: Int,
    /** The primary API host as `host:port`. Never the SDK key. */
    val host: String,
    /** Every leg's outcome, in order. */
    val legs: List<LegStatus>,
    /** Every configured leg answered auth-class, not just the primary. */
    val everyLegRejected: Boolean,
    /** The error [Loader.load] throws for the same cycle. */
    val underlying: LoaderException.AllUrlsFailed,
) : Exception("SDK key rejected (HTTP $status) by $host")

/**
 * `Basic base64("1:" + sdkKey)` (sdk-swift `Auth.swift`). api-delivery ignores
 * the username; every Quonfig SDK sends `1`.
 */
internal fun authHeaderValue(sdkKey: String): String = "Basic " + base64StdEncode("1:$sdkKey".toByteArray(Charsets.UTF_8))

/** Standard base64 with padding, from the base64url encoder (java.util.Base64 needs API 26). */
private fun base64StdEncode(bytes: ByteArray): String {
    val url = base64UrlEncode(bytes).replace('-', '+').replace('_', '/')
    return url + "=".repeat((4 - url.length % 4) % 4)
}

internal const val DEFAULT_DOMAIN: String = "quonfig.com"

/**
 * The ordered API base URLs (sdk-swift `URLs.swift`, SPEC.md:576-584): an
 * explicit list wins over `https://primary.<domain>` then
 * `https://secondary.<domain>`. A trailing slash is trimmed.
 */
internal fun resolveApiUrls(
    domain: String,
    apiUrls: List<String>?,
): List<String> {
    val d = domain.ifEmpty { DEFAULT_DOMAIN }
    return (apiUrls ?: listOf("https://primary.$d", "https://secondary.$d")).map { it.trimEnd('/') }
}

/** The telemetry base URL: an explicit URL wins over `https://telemetry.<domain>`. */
internal fun resolveTelemetryUrl(
    domain: String,
    telemetryUrl: String?,
): String = (telemetryUrl ?: "https://telemetry.${domain.ifEmpty { DEFAULT_DOMAIN }}").trimEnd('/')

/** `Quonfig-Android/<ver> (Android <release>)`. */
internal fun quonfigUserAgent(): String = "Quonfig-Android/${QuonfigVersion.NAME} (Android ${androidRelease()})"

private fun androidRelease(): String =
    try {
        android.os.Build.VERSION.RELEASE ?: "unknown"
    } catch (e: RuntimeException) {
        // JVM unit tests run against the android.jar stubs.
        "unknown"
    } catch (e: LinkageError) {
        "unknown"
    }

/**
 * Fetches the `eval-with-context` envelope with ETag conditional GETs and a
 * hedged primary/secondary fetch. Port of sdk-swift `Loader.swift`.
 *
 * - `GET <base>/api/v2/configs/eval-with-context/<ctx>?collectContextMode=<mode>`
 *   with Basic auth, User-Agent, Accept and the caller's headers (recomputed
 *   per request; the SDK's If-None-Match always wins).
 * - Per-URL `{etag, envelope}` LRU of 16, keyed by the full request URL, so an
 *   ETag is only replayed to the URL (and so the context) that minted it.
 * - 304 and 204 both mean "not modified" (Unleash #24). A 200 without an ETag
 *   evicts the entry.
 * - One cycle is hedged: the primary fires at once, the next URL after
 *   [hedgeDelay] or at once when every leg in flight has failed. The first
 *   2xx/304 wins and the other legs are cancelled. No sticky failover.
 */
internal class Loader(
    private val sdkKey: String,
    context: QuonfigContext,
    apiUrls: List<String>,
    private val collectContextMode: CollectContextMode = CollectContextMode.PERIODIC_EXAMPLE,
    private val userAgent: String = quonfigUserAgent(),
    private val customHeaders: () -> Map<String, String> = { emptyMap() },
    private val client: HttpClient = UrlConnectionHttpClient(),
    logSink: QuonfigLogSink? = null,
    private val hedgeDelay: Duration = DEFAULT_HEDGE_DELAY,
) {
    private val apiUrls: List<String> = apiUrls.map { it.trimEnd('/') }
    private val sink: QuonfigLogSink = logSink ?: AndroidLogSink

    init {
        require(apiUrls.isNotEmpty()) { "apiUrls must not be empty" }
    }

    /** The context the loader fetches for. Read once per cycle, before the first request. */
    @Volatile
    var context: QuonfigContext = context

    /**
     * The last failed cycle's per-leg failures (`primary=<host:port>: <error>; ...`),
     * for the init log lines. Hosts and short error classes only. Null until a
     * cycle fails; cleared by a successful cycle.
     */
    @Volatile
    var lastFailureSummary: String? = null
        private set

    /**
     * Whether any leg of the current (or last) cycle failed fast: a refusal, an
     * HTTP status, an undecodable body. A cycle with none hung (every leg timed out).
     */
    @Volatile
    var cycleHadFastFailure: Boolean = false
        private set

    private class CacheEntry(
        val etag: String,
        val envelope: EvalEnvelope,
    )

    /** Insertion-ordered: the first entry is the least recently stored. Guarded by itself. */
    private val cache = LinkedHashMap<String, CacheEntry>()
    private val warnedDroppedKeys = ConcurrentHashMap.newKeySet<String>()

    /** Test hook: the number of cached ETag entries. */
    val cacheCount: Int get() = synchronized(cache) { cache.size }

    /** A hedged fetch for the current context; auth rejection surfaces as its underlying error. */
    suspend fun load(): LoaderResult =
        try {
            loadForCurrentContext().result
        } catch (e: AuthRejectedException) {
            throw e.underlying
        }

    private sealed class LegEvent {
        class Done(
            val index: Int,
            val status: Int,
            val result: LoaderResult?,
            val error: Exception?,
        ) : LegEvent()

        object Hedge : LegEvent()
    }

    private class Failure(
        val index: Int,
        val status: Int,
        val error: Exception,
    )

    /**
     * One hedged cycle, plus the context it was built for. The context is read
     * once, before the first request, so an `updateContext` landing mid-cycle
     * cannot change which identity the result belongs to.
     *
     * @throws AuthRejectedException when the primary answered auth-class and no leg accepted.
     * @throws LoaderException.AllUrlsFailed when every leg failed otherwise.
     */
    suspend fun loadForCurrentContext(): ContextLoad = loadFor(context)

    /** One hedged cycle for [ctx], which the caller read from [context] (see [loadForCurrentContext]). */
    suspend fun loadFor(ctx: QuonfigContext): ContextLoad {
        val urls = apiUrls
        cycleHadFastFailure = false
        val failures = ArrayList<Failure>()

        val won: LoaderResult? =
            coroutineScope {
                val events = Channel<LegEvent>(Channel.UNLIMITED)
                val legs = ArrayList<Job>()
                var hedge: Job? = null
                var next = 0
                var inFlight = 0

                fun launchNext() {
                    val index = next++
                    inFlight++
                    legs += launch { events.send(fetchLeg(index, urls[index], ctx)) }
                    hedge?.cancel()
                    hedge = null
                    if (next < urls.size) {
                        hedge =
                            launch {
                                delay(hedgeDelay)
                                events.send(LegEvent.Hedge)
                            }
                    }
                }

                try {
                    launchNext()
                    var winner: LoaderResult? = null
                    while (winner == null && failures.size < urls.size) {
                        when (val event = events.receive()) {
                            LegEvent.Hedge -> if (next < urls.size) launchNext()
                            is LegEvent.Done -> {
                                inFlight--
                                winner = event.result
                                val error = event.error
                                if (error != null) {
                                    failures += Failure(event.index, event.status, error)
                                    if (!isTimeout(error)) cycleHadFastFailure = true
                                    if (inFlight == 0 && next < urls.size) launchNext()
                                }
                            }
                        }
                    }
                    winner
                } finally {
                    for (leg in legs) leg.cancel()
                    hedge?.cancel()
                }
            }

        if (won != null) {
            lastFailureSummary = null
            return ContextLoad(ctx, won)
        }

        failures.sortBy { it.index }
        val legs = failures.map { LegStatus(it.index, it.status) }
        val summary =
            failures.joinToString("; ") { "${legName(it.index)}=${hostPort(urls[it.index])}: ${shortError(it.error, it.status)}" }
        lastFailureSummary = summary
        val underlying = LoaderException.AllUrlsFailed("all API URLs failed: $summary")
        val accepted = legs.any { isAccepted(it.status) }
        val everyLeg = !accepted && legs.size == urls.size && legs.all { isAuthClass(it.status) }
        val primary = legs.firstOrNull()
        if (primary != null && primary.index == 0 && isAuthClass(primary.status) && !accepted) {
            throw AuthRejectedException(primary.status, hostPort(urls[0]), legs, everyLeg, underlying)
        }
        throw underlying
    }

    private suspend fun fetchLeg(
        index: Int,
        base: String,
        ctx: QuonfigContext,
    ): LegEvent {
        val status = intArrayOf(0)
        return try {
            val result = fetch(base, ctx, status)
            LegEvent.Done(index, status[0], result, null)
        } catch (e: CancellationException) {
            // Rethrow only when this leg itself was cancelled. A CancellationException
            // from the transport while the leg is active (an inner withTimeout, a
            // cancelled future) is a failed leg: swallowing it as a cancel would
            // never send Done, and the cycle would wait forever.
            currentCoroutineContext().ensureActive()
            LegEvent.Done(index, status[0], null, e)
        } catch (e: Exception) {
            LegEvent.Done(index, status[0], null, e)
        }
    }

    /** The request URL for [base] and [ctx]. */
    private fun url(
        base: String,
        ctx: QuonfigContext,
    ): String = "$base/api/v2/configs/eval-with-context/${ctx.encodedPathSegment()}?collectContextMode=${collectContextMode.wireValue}"

    /** One leg. [status] receives the HTTP status as soon as a response arrives, even when this throws. */
    private suspend fun fetch(
        base: String,
        ctx: QuonfigContext,
        status: IntArray,
    ): LoaderResult {
        val url = url(base, ctx)
        val headers = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
        headers["Authorization"] = authHeaderValue(sdkKey)
        headers["User-Agent"] = userAgent
        headers["Accept"] = "application/json"
        // Custom headers can replace the three above (sdk-swift parity), but are
        // applied before If-None-Match so the SDK's ETag header always wins.
        headers.putAll(customHeaders())
        val cached = synchronized(cache) { cache[url] }
        if (cached != null) headers["If-None-Match"] = cached.etag

        val response = client.execute(HttpRequest(url, headers))
        status[0] = response.status

        if (response.status == 304 || response.status == 204) {
            if (cached == null) {
                evict(url)
                throw LoaderException.NotModifiedWithoutCache()
            }
            return LoaderResult(notModified = true, envelope = cached.envelope)
        }
        if (response.status !in 200..299) throw LoaderException.HttpStatus(response.status)

        val decoded = EnvelopeDecoder.decode(response.body.toString(Charsets.UTF_8))
        for (key in decoded.droppedKeys) {
            if (warnedDroppedKeys.add(key)) {
                emit(QuonfigLogLevel.WARN, "[quonfig] dropped malformed config entry \"$key\"; other configs still load")
            }
        }
        val etag = response.header("ETag")
        if (!etag.isNullOrEmpty()) remember(url, CacheEntry(etag, decoded.envelope)) else evict(url)
        return LoaderResult(notModified = false, envelope = decoded.envelope)
    }

    private fun remember(
        key: String,
        entry: CacheEntry,
    ) = synchronized(cache) {
        cache.remove(key)
        cache[key] = entry
        while (cache.size > CACHE_LIMIT) cache.remove(cache.keys.first())
    }

    private fun evict(key: String) {
        synchronized(cache) { cache.remove(key) }
    }

    private fun emit(
        level: QuonfigLogLevel,
        message: String,
    ) {
        try {
            sink.emit(level, message)
        } catch (e: Exception) {
            // A failing sink must not break a fetch.
        }
    }

    internal companion object {
        /** How long a cycle waits on the legs in flight before firing the next URL (Swift `defaultHedgeDelay`). */
        val DEFAULT_HEDGE_DELAY: Duration = 2.seconds
        const val CACHE_LIMIT = 16

        /** A leg that ended on a transport timeout (a hang), not a fast error. */
        fun isTimeout(e: Exception): Boolean = e is SocketTimeoutException || e is CallTimeoutException

        /** 401/403/404/410: the statuses that say the SDK key is invalid or revoked. */
        fun isAuthClass(status: Int): Boolean = status == 401 || status == 403 || status == 404 || status == 410

        fun isAccepted(status: Int): Boolean = status in 200..299 || status == 304

        /** `primary`, `secondary`, then `url3`, `url4`, ... */
        fun legName(index: Int): String =
            when (index) {
                0 -> "primary"
                1 -> "secondary"
                else -> "url${index + 1}"
            }

        /** `host:port` of an API base, with the scheme's default port when none is given. */
        fun hostPort(base: String): String {
            val uri = runCatching { URI(base) }.getOrNull()
            val host = uri?.host ?: "unknown"
            val port = uri?.port?.takeIf { it >= 0 } ?: if (uri?.scheme == "http") 80 else 443
            return "$host:$port"
        }

        /**
         * A short, credential-free description of a leg's failure. Exception
         * messages can carry the request URL, whose path encodes the context,
         * so only the class name is kept.
         */
        fun shortError(
            e: Exception,
            status: Int,
        ): String =
            when {
                status > 0 && !isAccepted(status) -> "HTTP $status"
                e is EnvelopeDecodeException -> "HTTP $status: undecodable response"
                e is LoaderException -> e.message ?: e.javaClass.simpleName
                else -> e.javaClass.simpleName
            }
    }
}
