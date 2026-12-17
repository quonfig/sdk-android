package com.quonfig.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Resolved telemetry transport settings: the mobile column of the transport
 * policy (`project/plans/2026-09-24-sdk-telemetry-transport-policy.md`), the
 * same defaults as sdk-swift. Built from the `telemetry*` options.
 */
internal data class TelemetryPolicy(
    /** Tick cadence: one window per tick. */
    val flushInterval: Duration = DEFAULT_FLUSH_INTERVAL,
    /** Overall deadline of one POST (P1). */
    val timeout: Duration = DEFAULT_TIMEOUT,
    /** Retained (on-disk) queue cap in batches (P5). */
    val maxRetainedBatches: Int = DEFAULT_MAX_RETAINED_BATCHES,
    /** Retained (on-disk) queue cap in bytes (P5, mobile 512KB). */
    val maxRetainedBytes: Int = DEFAULT_MAX_RETAINED_BYTES,
    /** A retained batch older than this is discarded (P5). */
    val maxRetainedAge: Duration = DEFAULT_MAX_RETAINED_AGE,
    /** Distinct counters held in one window (P6). */
    val maxEvaluationSummaries: Int = DEFAULT_MAX_EVALUATION_SUMMARIES,
) {
    companion object {
        val DEFAULT_FLUSH_INTERVAL: Duration = 60.seconds
        val DEFAULT_TIMEOUT: Duration = 15.seconds
        const val DEFAULT_MAX_RETAINED_BATCHES: Int = 5
        const val DEFAULT_MAX_RETAINED_BYTES: Int = 524_288
        val DEFAULT_MAX_RETAINED_AGE: Duration = 5.minutes
        const val DEFAULT_MAX_EVALUATION_SUMMARIES: Int = 10_000

        /** Connect/TLS limit of a telemetry POST (P1), separate from the config fetch's. */
        val CONNECT_TIMEOUT: Duration = 5.seconds

        /** Budget of the final flush at shutdown (P8). */
        val FINAL_FLUSH_BUDGET: Duration = 5.seconds

        /** No send sooner than this after a failed POST (P4). */
        const val RESEND_FLOOR_MS: Long = 30_000

        /** `Retry-After` is honored up to this (P4). */
        const val RETRY_AFTER_CAP_MS: Long = 600_000

        /** At most one drop WARN per this interval while dropping continues (P7). */
        const val DROP_WARN_INTERVAL_MS: Long = 600_000

        fun from(o: QuonfigOptions): TelemetryPolicy =
            TelemetryPolicy(
                flushInterval = o.telemetryFlushInterval,
                timeout = o.telemetryTimeout,
                maxRetainedBatches = o.telemetryMaxRetainedBatches,
                maxRetainedBytes = o.telemetryMaxRetainedBytes,
                maxRetainedAge = o.telemetryMaxRetainedAge,
                maxEvaluationSummaries = o.telemetryMaxEvaluationSummaries,
            )
    }
}

/** A compact, ordered JSON writer for the telemetry body (keys in insertion order, so the bytes are deterministic). */
internal object TelemetryJson {
    fun write(v: JsonValue): String = StringBuilder().also { write(it, v) }.toString()

    fun write(
        sb: StringBuilder,
        v: JsonValue,
    ) {
        when (v) {
            JsonValue.Null -> sb.append("null")
            is JsonValue.Bool -> sb.append(v.value)
            is JsonValue.IntV -> sb.append(v.value)
            is JsonValue.Dbl -> sb.append(formatJsonDouble(v.value))
            is JsonValue.Str -> writeJsonString(sb, v.value)
            is JsonValue.Arr -> {
                sb.append('[')
                v.value.forEachIndexed { i, e ->
                    if (i > 0) sb.append(',')
                    write(sb, e)
                }
                sb.append(']')
            }
            is JsonValue.Obj -> {
                sb.append('{')
                var first = true
                for ((k, e) in v.value) {
                    if (!first) sb.append(',')
                    first = false
                    writeJsonString(sb, k)
                    sb.append(':')
                    write(sb, e)
                }
                sb.append('}')
            }
        }
    }
}

/** One retained batch as stored on disk. */
internal class StoredTelemetryBatch(
    val id: String,
    val body: ByteArray,
    val createdAt: Long,
)

/** The on-disk retained queue (sdk-swift `TelemetryQueueStore`): one file per serialized batch. */
internal interface TelemetryQueueStore {
    /** Every stored batch, oldest first. */
    fun load(): List<StoredTelemetryBatch>

    /**
     * Store [body] under [id] with create-new semantics. False when [id] is
     * already taken (the caller picks the next sequence); a storage error is
     * swallowed and counts as stored (the batch is still in memory).
     */
    fun save(
        id: String,
        body: ByteArray,
    ): Boolean

    fun remove(id: String)
}

/**
 * One file per batch, `<createdAt ms>-<process tag>-<seq>.json`, holding the
 * exact POST body (plan section 9, "Multi-process apps"). The process tag
 * keeps two processes of one app from colliding on a sequence number, and a
 * name is claimed with create-new semantics (the temp file is created
 * exclusively, and an existing batch is never replaced), so a restarted
 * process never overwrites a batch an earlier run left. Written to the temp
 * file and renamed, so a reader never sees half a batch. Failures are
 * swallowed: telemetry must never break the host app.
 */
internal class FileTelemetryQueueStore(
    val directory: File,
) : TelemetryQueueStore {
    override fun load(): List<StoredTelemetryBatch> {
        // A crash between write and rename leaves a temp file; it is never a valid
        // batch. A fresh one may be another process mid-write, so only stale ones go.
        val staleBefore = System.currentTimeMillis() - STALE_TEMP_MS
        directory
            .listFiles { f -> f.isFile && f.name.endsWith(TEMP_EXTENSION) && f.lastModified() < staleBefore }
            ?.forEach { it.delete() }
        val files = directory.listFiles { f -> f.isFile && f.name.endsWith(EXTENSION) } ?: return emptyList()
        return files.sortedBy { it.name }.mapNotNull { f ->
            val id = f.name.removeSuffix(EXTENSION)
            val ms = id.substringBefore('-').toLongOrNull()
            val body =
                try {
                    f.readBytes()
                } catch (e: Exception) {
                    null
                }
            if (ms == null || body == null) {
                f.delete()
                null
            } else {
                StoredTelemetryBatch(id, body, ms)
            }
        }
    }

    override fun save(
        id: String,
        body: ByteArray,
    ): Boolean {
        try {
            directory.mkdirs()
            val target = File(directory, id + EXTENSION)
            val tmp = File(directory, id + TEMP_EXTENSION)
            // Claim the name: the temp file is created exclusively (O_EXCL).
            if (target.exists() || !tmp.createNewFile()) return false
            try {
                tmp.writeBytes(body)
                if (target.exists()) return false
                // Best effort under D15 (one process): another process could still claim the
                // name between the check and the rename. A failed rename takes the next name.
                if (!tmp.renameTo(target)) return false
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        } catch (e: Exception) {
            // Best effort: the batch is still in memory for this process.
        }
        return true
    }

    override fun remove(id: String) {
        File(directory, id + EXTENSION).delete()
    }

    companion object {
        const val EXTENSION: String = ".json"
        const val TEMP_EXTENSION: String = ".tmp"

        /** A temp file older than this has no live writer left. */
        const val STALE_TEMP_MS: Long = 60_000

        fun batchId(
            createdAt: Long,
            processTag: String,
            sequence: Int,
        ): String = "%015d-%s-%08d".format(Locale.ROOT, createdAt, processTag, sequence)
    }
}

/**
 * Evaluation-summary telemetry: per-flag read counters, uploaded under the SDK
 * telemetry transport policy. Port of sdk-swift `SummaryAggregator` and
 * `TelemetryUploader`, with `reason` sent as the canonical INT code (plan
 * section 10, D8) and `clientName` `android`. It is the client's only telemetry:
 * context shapes and example contexts come from api-delivery
 * (`collectContextMode`), never from the client.
 *
 * One tick (the transport contract's tick model):
 * 1. Skip if a POST is in flight (P2); the live window keeps aggregating.
 * 2. Discard retained batches older than the max age (P5).
 * 3. Skip if fewer than 30s have passed since the last failure or a
 *    `Retry-After` (up to 600s) has not elapsed (P4).
 * 4. Serialize the live window once, write it to disk, append it to the
 *    queue; evict oldest past the batch and byte caps (P5).
 * 5. POST oldest-first, one at a time. 2xx: delete it, continue. Network
 *    error, timeout, 408, 429, 5xx: keep it, end the tick. 401/403/404: one
 *    ERROR, delete the queue, disable telemetry for the process. Other 4xx:
 *    drop that batch with one ERROR, continue (P3).
 *
 * A batch leaves the disk only after a 2xx or an explicit drop, and its bytes
 * are never rewritten, so a resend after a restart is byte-identical.
 * [record] is the exposure; the store calls it for exposed reads of present
 * keys only (D19 A).
 */
internal class TelemetryReporter(
    val postUrl: String,
    private val sdkKey: String,
    private val userAgent: String,
    private val client: HttpClient,
    private val instanceHash: String = UUID.randomUUID().toString(),
    private val clientVersion: String = QuonfigVersion.NAME,
    val policy: TelemetryPolicy = TelemetryPolicy(),
    private val queueStore: TelemetryQueueStore?,
    private val logSink: QuonfigLogSink,
    private val now: () -> Long = { System.currentTimeMillis() },
    /** Names this process's queue files ([processTag]); the main process and `:sync` never collide. */
    private val processTag: String = DEFAULT_PROCESS_TAG,
) {
    private data class CounterKey(
        val key: String,
        val type: String,
        val configId: String?,
        val reason: Int,
        val ruleIndex: Int?,
        val weightedValueIndex: Int?,
        val selectedValue: JsonValue,
    )

    private class RetainedBatch(
        val id: String,
        val body: ByteArray,
        val createdAt: Long,
        val oversize: Boolean,
    )

    private sealed class PostOutcome {
        class Response(
            val status: Int,
            val retryAfter: String?,
            val bodySnippet: String,
        ) : PostOutcome()

        class Failed(
            val detail: String,
        ) : PostOutcome()
    }

    // The live window. Guarded by countersLock (the read path takes only this lock).
    private val countersLock = Any()
    private var counters = LinkedHashMap<CounterKey, Long>()
    private var windowStart: Long = now()

    // Transport state. Guarded by lock; never held across a suspension or by a read.
    private val lock = Any()
    private val queue = ArrayList<RetainedBatch>()
    private var restored = false
    private var sequence = 0
    private var busy = false

    @Volatile private var disabled = false

    @Volatile private var closed = false
    private var lastFailureAt: Long? = null
    private var retryAfterUntil: Long? = null

    // Outage episode (P7).
    private var failuresSinceSuccess = 0
    private var firstFailureAt: Long? = null
    private var lastResult = ""
    private var lastDropWarnAt: Long? = null
    private var dropsSinceWarn = 0
    private var dropsThisOutage = 0

    // Rejected-batch (other 4xx) cadence.
    private var lastRejectErrorAt: Long? = null
    private var rejectsSinceError = 0

    private var loop: Job? = null

    // Record (the exposure)

    /** Count one exposed read. Never blocks on I/O; past the key cap, new counters are dropped (P6). */
    fun record(
        key: String,
        details: EvaluationDetails,
        wire: WireValue,
    ) {
        if (disabled || closed) return
        val ck =
            CounterKey(
                key = key,
                type = details.configType ?: "",
                configId = details.configId,
                reason = reasonCode(details.reason),
                ruleIndex = details.ruleIndex,
                weightedValueIndex = details.weightedValueIndex,
                selectedValue = selectedValue(wire, details.value),
            )
        synchronized(countersLock) {
            val n = counters[ck]
            if (n == null && counters.size >= policy.maxEvaluationSummaries) return
            counters[ck] = (n ?: 0) + 1
        }
    }

    // Tick loop

    /** Start the flush loop in [scope]: one tick every flush interval, each on [context]. Idempotent. */
    fun start(
        scope: CoroutineScope,
        context: CoroutineContext,
    ) {
        synchronized(lock) {
            if (loop != null || disabled || closed) return
            loop =
                scope.launch(context) {
                    val interval = policy.flushInterval
                    while (isActive) {
                        delay(interval)
                        // A tick is its own child, so a hung POST does not delay the
                        // next tick; that tick then skips (P2).
                        launch { tick() }
                    }
                }
        }
    }

    /**
     * Stop the loop without waiting (ON_STOP; plan section 9, D7). A tick in
     * flight is cancelled and its batch stays queued. [start] resumes it.
     */
    fun pause() {
        val job = synchronized(lock) { loop.also { loop = null } }
        job?.cancel()
    }

    /** Stop the loop and abort a POST in flight (the batch stays queued). Does not flush. */
    suspend fun stop() {
        val job = synchronized(lock) { loop.also { loop = null } }
        job?.cancelAndJoin()
    }

    /** One tick of the contract's model. Respects one-POST-in-flight, the 30s floor and `Retry-After`. Never throws. */
    suspend fun tick() {
        synchronized(lock) {
            if (disabled || closed || busy) return
            restoreIfNeeded()
            expire()
            if (!sendAllowed()) return
        }
        val body = serializeWindow()
        synchronized(lock) {
            if (body != null) append(body)
            if (queue.isEmpty() || disabled || closed || busy) return
            busy = true
        }
        try {
            drain()
        } finally {
            synchronized(lock) { busy = false }
        }
    }

    /**
     * The final flush at shutdown (P8, sdk-swift `flushOnBackground`):
     * serialize the live window and write it to disk first, then POST it once
     * within [budget]. The retained queue is not drained. If a POST is already
     * in flight, or the 30s floor or `Retry-After` has not elapsed, nothing is
     * sent; the window is on disk for the next start. Afterwards the reporter
     * records and sends nothing more, and a drain still in flight stops after
     * its current POST.
     */
    suspend fun finalFlush(budget: Duration = TelemetryPolicy.FINAL_FLUSH_BUDGET) {
        flushWindowOnce(budget, close = true)
    }

    /**
     * The flush on ON_STOP (plan section 9, sdk-swift `flushOnBackground`): the
     * same disk-first, one-POST flush as [finalFlush], but the reporter keeps
     * running. The OS may kill the process during the POST; the batch is
     * already on disk and is sent on the next start.
     */
    suspend fun flushOnBackground(budget: Duration = TelemetryPolicy.FINAL_FLUSH_BUDGET) {
        flushWindowOnce(budget, close = false)
    }

    private suspend fun flushWindowOnce(
        budget: Duration,
        close: Boolean,
    ) {
        val batch =
            synchronized(lock) {
                if (closed) return
                if (close) closed = true
                if (disabled) return
                val body = serializeWindow() ?: return
                restoreIfNeeded()
                val b = append(body)
                if (busy || !sendAllowed() || queue.none { it === b }) return
                busy = true
                b
            }
        try {
            attempt(batch, minOf(budget, policy.timeout))
        } finally {
            synchronized(lock) { busy = false }
        }
    }

    // Transport

    /** Restore batches retained on disk by an earlier process, re-applying the caps oldest-first. Under [lock]. */
    private fun restoreIfNeeded() {
        if (restored) return
        restored = true
        val stored =
            try {
                queueStore?.load() ?: emptyList()
            } catch (e: Exception) {
                emptyList()
            }
        val kept = ArrayList<RetainedBatch>()
        for (s in stored) {
            if (s.body.size > policy.maxRetainedBytes) {
                queueStore?.remove(s.id)
                continue
            }
            kept.add(RetainedBatch(s.id, s.body, s.createdAt, oversize = false))
        }
        while (kept.size > policy.maxRetainedBatches || kept.sumOf { it.body.size } > policy.maxRetainedBytes) {
            queueStore?.remove(kept.removeAt(0).id)
        }
        queue.addAll(0, kept)
    }

    /** Discard retained batches older than the max age (P5). Each is a drop. Under [lock]. */
    private fun expire() {
        val t = now()
        val maxAge = policy.maxRetainedAge.inWholeMilliseconds
        for (batch in queue.filter { t - it.createdAt > maxAge }) {
            remove(batch.id)
            recordDrop("batch older than ${(maxAge / 60_000.0).roundToLong()} min")
        }
    }

    /** The 30s floor after a failure and any `Retry-After` have both elapsed. Under [lock]. */
    private fun sendAllowed(): Boolean {
        val t = now()
        lastFailureAt?.let { if (t < it + TelemetryPolicy.RESEND_FLOOR_MS) return false }
        retryAfterUntil?.let { if (t < it) return false }
        return true
    }

    /**
     * Append a serialized window: write it to disk, then evict oldest past the
     * caps. A batch over the byte cap stays in memory for its one POST only.
     * Under [lock].
     */
    private fun append(body: ByteArray): RetainedBatch {
        val createdAt = now()
        val oversize = body.size > policy.maxRetainedBytes
        var id: String
        var attempts = 0
        while (true) {
            sequence++
            id = FileTelemetryQueueStore.batchId(createdAt, processTag, sequence)
            if (oversize || queueStore == null) break
            val stored =
                try {
                    queueStore.save(id, body)
                } catch (e: Exception) {
                    true // Best effort.
                }
            // A taken name belongs to a batch an earlier run left: take the next sequence.
            if (stored || ++attempts >= MAX_NAME_ATTEMPTS) break
        }
        val batch = RetainedBatch(id, body, createdAt, oversize)
        queue.add(batch)
        while (true) {
            val retained = queue.filter { !it.oversize }
            if (retained.size <= policy.maxRetainedBatches && retained.sumOf { it.body.size } <= policy.maxRetainedBytes) break
            remove(retained.first().id)
            recordDrop("retained queue full")
        }
        return batch
    }

    /** Under [lock]. */
    private fun remove(id: String) {
        val i = queue.indexOfFirst { it.id == id }
        if (i < 0) return
        val batch = queue.removeAt(i)
        if (!batch.oversize) {
            try {
                queueStore?.remove(id)
            } catch (e: Exception) {
                // Best effort.
            }
        }
    }

    /** POST retained batches oldest-first, one at a time; stop at the first retryable failure. */
    private suspend fun drain() {
        while (true) {
            val batch = synchronized(lock) { if (disabled || closed) null else queue.firstOrNull() } ?: break
            if (!attempt(batch, policy.timeout)) break
        }
        synchronized(lock) {
            // Oversize batches are never carried across ticks.
            for (batch in queue.filter { it.oversize }) {
                remove(batch.id)
                recordDrop("batch larger than the byte cap")
            }
        }
    }

    /** POST one batch and apply the outcome. Returns whether a drain may continue. Cancellation keeps the batch. */
    private suspend fun attempt(
        batch: RetainedBatch,
        timeout: Duration,
    ): Boolean {
        val outcome = post(batch.body, timeout)
        synchronized(lock) {
            when (outcome) {
                is PostOutcome.Failed -> {
                    onRetryableFailure(batch, outcome.detail, null)
                    return false
                }
                is PostOutcome.Response ->
                    when (classify(outcome.status)) {
                        StatusClass.OK -> {
                            remove(batch.id)
                            onSuccess()
                            return true
                        }
                        StatusClass.RETRYABLE -> {
                            onRetryableFailure(batch, outcome.status.toString(), outcome.retryAfter)
                            return false
                        }
                        StatusClass.AUTH -> {
                            disable(outcome.status)
                            return false
                        }
                        StatusClass.REJECTED -> {
                            remove(batch.id)
                            onRejected(outcome.status, batch.body.size, outcome.bodySnippet)
                            return true
                        }
                    }
            }
        }
    }

    private suspend fun post(
        body: ByteArray,
        timeout: Duration,
    ): PostOutcome {
        val request =
            HttpRequest(
                url = postUrl,
                headers =
                    mapOf(
                        "Authorization" to authHeaderValue(sdkKey),
                        "User-Agent" to userAgent,
                        "Content-Type" to "application/json",
                        "Accept" to "application/json",
                    ),
                method = "POST",
                body = body,
            )
        return try {
            val response = withTimeoutOrNull(timeout) { client.execute(request) } ?: return PostOutcome.Failed("timeout")
            PostOutcome.Response(
                response.status,
                response.header("Retry-After"),
                String(response.body.copyOf(minOf(response.body.size, 200)), Charsets.UTF_8),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: CallTimeoutException) {
            PostOutcome.Failed("timeout")
        } catch (e: java.net.SocketTimeoutException) {
            PostOutcome.Failed("timeout")
        } catch (e: Exception) {
            PostOutcome.Failed("network error: ${e.javaClass.simpleName}")
        }
    }

    // Outcomes and logging (P7). All under [lock].

    private fun onSuccess() {
        if (failuresSinceSuccess == 0) return
        val t = now()
        val seconds = ((t - (firstFailureAt ?: t)) / 1000.0).roundToLong()
        log(
            QuonfigLogLevel.INFO,
            "Telemetry recovered: POST succeeded after $failuresSinceSuccess failed attempt(s) over ${seconds}s;" +
                " $dropsThisOutage batch(es) were dropped.",
        )
        failuresSinceSuccess = 0
        firstFailureAt = null
        dropsThisOutage = 0
        lastDropWarnAt = null
        dropsSinceWarn = 0
    }

    private fun onRetryableFailure(
        batch: RetainedBatch,
        result: String,
        retryAfter: String?,
    ) {
        val t = now()
        failuresSinceSuccess++
        if (firstFailureAt == null) firstFailureAt = t
        lastFailureAt = t
        lastResult = result
        parseRetryAfterMillis(retryAfter, t)?.let { retryAfterUntil = t + it }
        val floorAt = t + TelemetryPolicy.RESEND_FLOOR_MS
        val nextMs = maxOf(floorAt, retryAfterUntil ?: floorAt) - t
        log(
            QuonfigLogLevel.DEBUG,
            "Telemetry POST failed ($result); ${queue.size} batch(es) / ${retainedBytesTotal()} bytes retained," +
                " next send in >= ${(nextMs + 999) / 1000}s",
        )
        if (batch.oversize) {
            remove(batch.id)
            recordDrop("batch larger than the byte cap")
        }
    }

    private fun disable(status: Int) {
        val hint = if (status == 404) "wrong telemetryUrl" else "the SDK key was rejected"
        log(
            QuonfigLogLevel.ERROR,
            "Telemetry disabled for this process: $postUrl answered $status ($hint). Flag evaluation is unaffected.",
        )
        for (batch in queue.toList()) remove(batch.id)
        queue.clear()
        synchronized(countersLock) { counters = LinkedHashMap() }
        disabled = true
        loop?.cancel()
        loop = null
    }

    private fun onRejected(
        status: Int,
        bytes: Int,
        bodySnippet: String,
    ) {
        val t = now()
        val last = lastRejectErrorAt
        if (last != null && t - last < TelemetryPolicy.DROP_WARN_INTERVAL_MS) {
            rejectsSinceError++
            log(QuonfigLogLevel.DEBUG, "Telemetry batch rejected with $status and dropped ($bytes bytes)")
            return
        }
        val more = if (rejectsSinceError > 0) ", $rejectsSinceError more since the last report" else ""
        log(
            QuonfigLogLevel.ERROR,
            "Telemetry batch rejected with $status and dropped ($bytes bytes$more): $bodySnippet." +
                " This is likely an SDK bug; please report it.",
        )
        lastRejectErrorAt = t
        rejectsSinceError = 0
    }

    private fun recordDrop(reason: String) {
        val t = now()
        dropsSinceWarn++
        dropsThisOutage++
        val last = lastResult.ifEmpty { "none" }
        val warnedAt = lastDropWarnAt
        if (warnedAt != null) {
            if (t - warnedAt >= TelemetryPolicy.DROP_WARN_INTERVAL_MS) {
                val minutes = ((t - warnedAt) / 60_000.0).roundToLong()
                log(
                    QuonfigLogLevel.WARN,
                    "Telemetry still dropping data: $dropsSinceWarn batch(es) dropped in the last $minutes min" +
                        " (last POST result: $last); retained queue ${queue.size} batches, ${retainedBytesTotal()} bytes.",
                )
                lastDropWarnAt = t
                dropsSinceWarn = 0
            } else {
                log(QuonfigLogLevel.DEBUG, "Telemetry dropped a batch: $reason; $dropsSinceWarn since the last warning")
            }
            return
        }
        log(
            QuonfigLogLevel.WARN,
            "Telemetry is dropping data: $reason (last POST result: $last). $dropsThisOutage batch(es) dropped so far;" +
                " retained queue ${queue.size}/${policy.maxRetainedBatches} batches, ${retainedBytesTotal()} bytes." +
                " Flag evaluation is unaffected; further drops log at debug with a summary every 10 min.",
        )
        lastDropWarnAt = t
        dropsSinceWarn = 0
    }

    private fun retainedBytesTotal(): Int = queue.sumOf { it.body.size }

    private fun log(
        level: QuonfigLogLevel,
        message: String,
    ) = emitSafely(logSink, level, "[quonfig] $message")

    // Window

    /**
     * Serialize the live window into one POST body and reset it; null when the
     * window is empty (no batch, no POST). This is the only serialization: the
     * bytes are retained and resent as they are (P5, P9).
     */
    private fun serializeWindow(): ByteArray? {
        val t = now()
        val (start, snapshot) =
            synchronized(countersLock) {
                val start = windowStart
                windowStart = t
                if (counters.isEmpty()) return null
                val snap = counters
                counters = LinkedHashMap()
                start to snap
            }
        // One summary per {key, type}, holding a counter per evaluated value, in first-seen order.
        val grouped = LinkedHashMap<Pair<String, String>, MutableList<JsonValue>>()
        for ((ck, count) in snapshot) {
            val counter = LinkedHashMap<String, JsonValue>()
            ck.configId?.let { counter["configId"] = JsonValue.Str(it) }
            counter["reason"] = JsonValue.IntV(ck.reason.toLong())
            ck.ruleIndex?.let { counter["ruleIndex"] = JsonValue.IntV(it.toLong()) }
            ck.weightedValueIndex?.let { counter["weightedValueIndex"] = JsonValue.IntV(it.toLong()) }
            counter["selectedValue"] = ck.selectedValue
            counter["count"] = JsonValue.IntV(count)
            grouped.getOrPut(ck.key to ck.type) { ArrayList() }.add(JsonValue.Obj(counter))
        }
        val summaries =
            grouped.map { (k, cs) ->
                JsonValue.Obj(
                    linkedMapOf(
                        "key" to JsonValue.Str(k.first),
                        "type" to JsonValue.Str(k.second),
                        "counters" to JsonValue.Arr(cs),
                    ),
                )
            }
        val window =
            JsonValue.Obj(
                linkedMapOf(
                    "start" to JsonValue.IntV(start),
                    "end" to JsonValue.IntV(t),
                    "summaries" to JsonValue.Arr(summaries),
                ),
            )
        val body =
            JsonValue.Obj(
                linkedMapOf(
                    "instanceHash" to JsonValue.Str(instanceHash),
                    "clientName" to JsonValue.Str(CLIENT_NAME),
                    "clientVersion" to JsonValue.Str(clientVersion),
                    "events" to JsonValue.Arr(listOf(JsonValue.Obj(linkedMapOf("summaries" to window)))),
                ),
            )
        return TelemetryJson.write(body).toByteArray(Charsets.UTF_8)
    }

    // Inspection (the contract's vocabulary)

    /** `retained_count`: retained batches, excluding the live window. */
    val retainedCount: Int get() = synchronized(lock) { queue.size }

    /** `retained_bytes`. */
    val retainedBytes: Int get() = synchronized(lock) { retainedBytesTotal() }

    /** `telemetry_enabled()`. */
    val isEnabled: Boolean get() = !disabled

    val isPostInFlight: Boolean get() = synchronized(lock) { busy }

    /** Counters in the live window. */
    val counterCount: Int get() = synchronized(countersLock) { counters.size }

    val isRunning: Boolean get() = synchronized(lock) { loop?.isActive == true }

    val httpClientForTesting: HttpClient get() = client

    private enum class StatusClass { OK, RETRYABLE, AUTH, REJECTED }

    companion object {
        const val CLIENT_NAME: String = "android"

        /** 2xx ok; 401, 403, 404 auth; 408, 429, 5xx retryable; any other status rejected (P3). */
        private fun classify(status: Int): StatusClass =
            when (status) {
                in 200..299 -> StatusClass.OK
                401, 403, 404 -> StatusClass.AUTH
                408, 429, in 500..599 -> StatusClass.RETRYABLE
                else -> StatusClass.REJECTED
            }

        /** The production reporter for [options], queueing under [baseDir] (the app's `noBackupFilesDir`). Null when telemetry is off. */
        fun create(
            options: QuonfigOptions,
            baseDir: File,
            logSink: QuonfigLogSink?,
            processTag: String = DEFAULT_PROCESS_TAG,
        ): TelemetryReporter? {
            if (!options.collectEvaluationSummaries) return null
            val policy = TelemetryPolicy.from(options)
            return TelemetryReporter(
                postUrl = endpoint(options),
                sdkKey = options.sdkKey,
                userAgent = quonfigUserAgent(),
                client =
                    UrlConnectionHttpClient(
                        connectTimeout = TelemetryPolicy.CONNECT_TIMEOUT,
                        readTimeout = policy.timeout,
                        callTimeout = policy.timeout,
                    ),
                policy = policy,
                queueStore = FileTelemetryQueueStore(queueDirectory(baseDir, options)),
                logSink = logSink ?: AndroidLogSink,
                processTag = processTag,
            )
        }

        /** The tag of a process whose name is unknown (tests, or no name could be read). */
        const val DEFAULT_PROCESS_TAG: String = "00000000"

        /** How many sequence numbers a new batch tries before it stays in memory only. */
        const val MAX_NAME_ATTEMPTS: Int = 8

        /** An 8-hex tag for [processName], so queue file names never carry the package name. */
        fun processTag(processName: String): String = sha256Hex(processName.toByteArray(Charsets.UTF_8)).take(8)

        /** `<telemetry base>/api/v1/telemetry/` (trailing slash, as sdk-swift and sdk-javascript). */
        fun endpoint(options: QuonfigOptions): String = resolveTelemetryUrl(options.domain, options.telemetryUrl) + "/api/v1/telemetry/"

        /**
         * `<baseDir>/com.quonfig.android/telemetry/<hash>`: one queue per (SDK key,
         * endpoint), so a batch is only ever resent with the key and URL it was
         * built for. Hashed, so the key never lands on disk in clear text.
         */
        fun queueDirectory(
            baseDir: File,
            options: QuonfigOptions,
        ): File {
            val ns = sha256Hex("${options.sdkKey}|${endpoint(options)}".toByteArray(Charsets.UTF_8)).take(16)
            return File(File(File(baseDir, "com.quonfig.android"), "telemetry"), ns)
        }

        /** The canonical INT reason (sdk-javascript, the backend SDKs): 1 STATIC .. 5 ERROR. */
        fun reasonCode(reason: EvaluationReason): Int =
            when (reason) {
                EvaluationReason.STATIC -> 1
                EvaluationReason.TARGETING_MATCH -> 2
                EvaluationReason.SPLIT -> 3
                EvaluationReason.DEFAULT -> 4
                EvaluationReason.ERROR -> 5
            }

        /**
         * `{ <wire type>: <value as delivered> }`; `string_list` as
         * `{"values": [...]}` and json as the graph itself (`{"json": v}`, as
         * sdk-swift, D18 A). A value that does not fit its own type, or a
         * stored null, is sent as `{}`.
         */
        fun selectedValue(
            wire: WireValue,
            value: QuonfigValue?,
        ): JsonValue {
            val raw = wire.value
            if (value == null || value == QuonfigValue.Null || raw == null || raw == JsonValue.Null) return EMPTY
            val inner =
                when (wire.type) {
                    "string_list" -> JsonValue.Obj(mapOf("values" to raw))
                    else -> raw
                }
            return JsonValue.Obj(mapOf(wire.type to inner))
        }

        private val EMPTY = JsonValue.Obj(emptyMap())

        /**
         * `Retry-After` (delta-seconds, or an HTTP-date relative to [now]; a
         * past date is 0) in milliseconds, clamped to 600s. Null when absent or
         * unparseable.
         */
        fun parseRetryAfterMillis(
            header: String?,
            now: Long,
        ): Long? {
            val raw = header?.trim()
            if (raw.isNullOrEmpty()) return null
            val ms =
                if (raw.all { it.isDigit() }) {
                    (raw.toLongOrNull() ?: Long.MAX_VALUE).coerceAtMost(TelemetryPolicy.RETRY_AFTER_CAP_MS / 1000) * 1000
                } else {
                    val f = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
                    f.timeZone = TimeZone.getTimeZone("GMT")
                    val at =
                        try {
                            f.parse(raw)?.time
                        } catch (e: ParseException) {
                            null
                        } ?: return null
                    maxOf(0, at - now)
                }
            return minOf(ms, TelemetryPolicy.RETRY_AFTER_CAP_MS)
        }
    }
}
