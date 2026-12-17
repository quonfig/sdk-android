package com.quonfig.android

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * An immutable view of the resolved configs. Getters read one reference and
 * coerce, so they never block on a writer (sdk-swift `ResolvedSnapshot`).
 */
internal class ResolvedSnapshot(
    val evaluations: Map<String, Evaluation>,
    /** `Meta.generation` of the held envelope; 0 before the first apply or when unversioned. */
    val generation: Long,
    /** True once any envelope (live, cache or an empty context-switch one) was applied. */
    val ready: Boolean,
) {
    companion object {
        val EMPTY = ResolvedSnapshot(emptyMap(), 0, false)
    }
}

/**
 * The in-memory store: the resolved envelope, subscribers and
 * reads-before-ready queue, plus the synchronous typed getters. Port of
 * sdk-swift `Store.swift`.
 *
 * Reads go through an [AtomicReference] snapshot and never block or throw.
 * Mutation is serialized on [lock]; subscriber and ready callbacks run on the
 * mutating thread after the snapshot is published (the client posts them to
 * the main thread).
 */
internal class Store(
    logSink: QuonfigLogSink? = null,
) {
    private val snapshot = AtomicReference(ResolvedSnapshot.EMPTY)
    private val lock = Any()
    private val sink: QuonfigLogSink = logSink ?: AndroidLogSink
    private val readFailures = ReadFailureWarnings(sink)

    private val subscribers = ConcurrentHashMap<Long, () -> Unit>()
    private val nextSubscriberId = AtomicLong()
    private val pendingReady = ArrayList<() -> Unit>()
    private val readyWaiters = LinkedHashMap<Long, () -> Unit>()
    private var nextReadyWaiterId = 0L

    /** Fingerprint of the context the held snapshot belongs to; null until tagged. */
    private var contextTag: String? = null

    /**
     * Receives one call per EXPOSED read of a present key (telemetry), with the
     * wire value as delivered (its type names the telemetry `selectedValue`).
     * Null disables recording. Must not block.
     */
    @Volatile
    var exposureRecorder: ((String, EvaluationDetails, WireValue) -> Unit)? = null

    val isReady: Boolean get() = snapshot.get().ready

    /** The held `Meta.generation` watermark. */
    val heldGeneration: Long get() = snapshot.get().generation

    // Mutation

    /** Apply an envelope under the reject-older guard. Returns whether the resolved values changed. */
    fun apply(envelope: EvalEnvelope): Boolean = install(envelope, rejectOlder = true)

    /** Tag the store with the context its snapshot belongs to. */
    fun setContextTag(tag: String) {
        synchronized(lock) { contextTag = tag }
    }

    /**
     * Apply [envelope] only if it was fetched for the current context. Returns
     * false, installing nothing, for another context's result; true for a
     * current-context result even when the generation guard refuses it.
     */
    fun applyIfCurrent(
        envelope: EvalEnvelope,
        contextTag: String,
    ): Boolean {
        val callbacks: Callbacks
        synchronized(lock) {
            if (this.contextTag != null && this.contextTag != contextTag) return false
            callbacks = installLocked(envelope, rejectOlder = true)
        }
        callbacks.run(sink)
        return true
    }

    /**
     * Switch to a new context: install its cached envelope unconditionally (the
     * guard is bypassed, the old watermark belongs to another context), or an
     * empty ready envelope. A no-op returning false when [contextTag] is already current.
     */
    fun resetForContextSwitch(
        cached: EvalEnvelope?,
        contextTag: String,
    ): Boolean {
        val callbacks: Callbacks
        synchronized(lock) {
            if (this.contextTag == contextTag) return false
            this.contextTag = contextTag
            callbacks = installLocked(cached ?: EvalEnvelope(emptyMap(), EvalMeta("", "")), rejectOlder = false)
        }
        callbacks.run(sink)
        return true
    }

    private fun install(
        envelope: EvalEnvelope,
        rejectOlder: Boolean,
    ): Boolean {
        val callbacks = synchronized(lock) { installLocked(envelope, rejectOlder) }
        callbacks.run(sink)
        return callbacks.changed
    }

    private class Callbacks(
        val changed: Boolean,
        val ready: List<() -> Unit>,
        val notify: List<() -> Unit>,
    ) {
        /**
         * Runs each callback in isolation: one that throws is logged and the rest still run.
         *
         * Callbacks run outside the lock on the installing thread, so two concurrent
         * installs (a poll and an `updateContext` refetch) can deliver out of order or
         * overlap. Swift's actor serializes them; the client matches that by posting
         * public listeners to the main thread (`Quonfig.subscribe`).
         */
        fun run(sink: QuonfigLogSink) {
            for (cb in ready + notify) runIsolated(cb, sink)
        }
    }

    private fun runCallback(cb: () -> Unit) = runIsolated(cb, sink)

    private fun installLocked(
        envelope: EvalEnvelope,
        rejectOlder: Boolean,
    ): Callbacks {
        val current = snapshot.get()
        val wasReady = current.ready
        val incomingGen = envelope.meta.generation

        // Reject-older guard (spec 5f): once ready, a versioned snapshot strictly
        // older than the held one is dropped. Generation <= 0 always installs.
        if (rejectOlder && wasReady && incomingGen > 0 && incomingGen < current.generation) {
            return Callbacks(false, emptyList(), emptyList())
        }

        // Full Evaluation equality: unlike Swift's envelopeHash (value type, value,
        // reason, ruleIndex, weightedValueIndex), a configId/configType-only change
        // also notifies here. Harmless, and it keeps the held snapshot's metadata fresh.
        val changed = !wasReady || current.evaluations != envelope.evaluations
        if (changed || current.generation != incomingGen) {
            snapshot.set(ResolvedSnapshot(envelope.evaluations.toMap(), incomingGen, ready = true))
        }

        val ready =
            if (wasReady) {
                emptyList()
            } else {
                (pendingReady + readyWaiters.values).also {
                    pendingReady.clear()
                    readyWaiters.clear()
                }
            }
        return Callbacks(changed, ready, if (changed) subscribers.values.toList() else emptyList())
    }

    /** Register a listener for every change to the resolved values. Close the result to unsubscribe. */
    fun subscribe(listener: () -> Unit): AutoCloseable {
        val id = nextSubscriberId.getAndIncrement()
        subscribers[id] = listener
        val closed = AtomicBoolean(false)
        return AutoCloseable { if (closed.compareAndSet(false, true)) subscribers.remove(id) }
    }

    /** Run [callback] now if ready, else once on the first apply. */
    fun onReady(callback: () -> Unit) {
        val runNow =
            synchronized(lock) {
                if (snapshot.get().ready) {
                    true
                } else {
                    pendingReady.add(callback)
                    false
                }
            }
        if (runNow) runCallback(callback)
    }

    /** Like [onReady], but returns an id for [removeReadyWaiter]; null when it already ran. */
    fun addReadyWaiter(callback: () -> Unit): Long? {
        val id =
            synchronized(lock) {
                if (snapshot.get().ready) {
                    null
                } else {
                    (nextReadyWaiterId++).also { readyWaiters[it] = callback }
                }
            }
        if (id == null) runCallback(callback)
        return id
    }

    fun removeReadyWaiter(id: Long) {
        synchronized(lock) { readyWaiters.remove(id) }
    }

    // Typed getters (qfg-zvyy). Missing keys and a not-ready store return the
    // default silently; a wrong-type or malformed value returns the default and
    // logs one WARN per key. isEnabled also WARNs once for a missing key.

    fun isEnabled(
        key: String,
        logExposure: Boolean = true,
    ): Boolean {
        if (!snapshot.get().ready) return false
        val ev = resolved(key, logExposure)
        if (ev == null) {
            readFailures.warnOnce(key, "no config with this key")
            return false
        }
        return (readValue(key, ev, QuonfigValueType.BOOL) as? QuonfigValue.Bool)?.value ?: false
    }

    fun string(
        key: String,
        default: String,
        logExposure: Boolean = true,
    ): String = (readTyped(key, QuonfigValueType.STRING, logExposure) as? QuonfigValue.Str)?.value ?: default

    fun int(
        key: String,
        default: Long,
        logExposure: Boolean = true,
    ): Long = (readTyped(key, QuonfigValueType.INT, logExposure) as? QuonfigValue.IntV)?.value ?: default

    fun double(
        key: String,
        default: Double,
        logExposure: Boolean = true,
    ): Double = (readTyped(key, QuonfigValueType.DOUBLE, logExposure) as? QuonfigValue.Dbl)?.value ?: default

    fun stringList(
        key: String,
        default: List<String>,
        logExposure: Boolean = true,
    ): List<String> = (readTyped(key, QuonfigValueType.STRING_LIST, logExposure) as? QuonfigValue.StrList)?.value ?: default

    fun durationMillis(
        key: String,
        defaultMillis: Long,
        logExposure: Boolean = true,
    ): Long {
        val s = (readTyped(key, QuonfigValueType.DURATION, logExposure) as? QuonfigValue.Str)?.value ?: return defaultMillis
        return parseIsoDurationMillis(s) ?: defaultMillis
    }

    fun duration(
        key: String,
        default: Duration,
        logExposure: Boolean = true,
    ): Duration {
        val s = (readTyped(key, QuonfigValueType.DURATION, logExposure) as? QuonfigValue.Str)?.value ?: return default
        return parseIsoDurationMillis(s)?.milliseconds ?: default
    }

    /** Any JSON value of a json config, as plain Kotlin values (D2b A), or null. */
    fun json(key: String): Any? = (readTyped(key, QuonfigValueType.JSON, logExposure = true) as? QuonfigValue.Json)?.value

    /**
     * Details with the value coerced to its own config type. A value that does
     * not fit its type is ERROR / TYPE_MISMATCH with no value. No exposure.
     */
    fun details(key: String): EvaluationDetails {
        val snap = snapshot.get()
        if (!snap.ready) return errorDetails(null, EvaluationErrorCode.PROVIDER_NOT_READY)
        val ev = snap.evaluations[key] ?: return errorDetails(null, EvaluationErrorCode.FLAG_NOT_FOUND)
        val value = coerce(ev.value) ?: return errorDetails(ev, EvaluationErrorCode.TYPE_MISMATCH)
        return successDetails(ev, value)
    }

    /** Details with the value read as [type] under the getter rules. Logs once per key on mismatch. No exposure. */
    fun details(
        key: String,
        type: QuonfigValueType,
    ): EvaluationDetails {
        val snap = snapshot.get()
        if (!snap.ready) return errorDetails(null, EvaluationErrorCode.PROVIDER_NOT_READY)
        val ev = snap.evaluations[key] ?: return errorDetails(null, EvaluationErrorCode.FLAG_NOT_FOUND)
        val value = readValue(key, ev, type) ?: return errorDetails(ev, EvaluationErrorCode.TYPE_MISMATCH)
        return successDetails(ev, value)
    }

    // Internals

    private fun readTyped(
        key: String,
        type: QuonfigValueType,
        logExposure: Boolean,
    ): QuonfigValue? {
        val ev = resolved(key, logExposure) ?: return null
        return readValue(key, ev, type)
    }

    private fun readValue(
        key: String,
        ev: Evaluation,
        type: QuonfigValueType,
    ): QuonfigValue? =
        when (val r = typedValue(ev.value, type)) {
            is TypedRead.Ok -> r.value
            is TypedRead.Failed -> {
                readFailures.warnOnce(key, r.message)
                null
            }
        }

    /** The evaluation for [key], recording an exposure when asked. Null when not ready or absent. */
    private fun resolved(
        key: String,
        logExposure: Boolean,
    ): Evaluation? {
        val snap = snapshot.get()
        if (!snap.ready) return null
        val ev = snap.evaluations[key] ?: return null
        val recorder = exposureRecorder
        if (logExposure && recorder != null) {
            val coerced = coerce(ev.value)
            val details = if (coerced == null) successDetails(ev, null, EvaluationReason.ERROR) else successDetails(ev, coerced)
            try {
                recorder(key, details, ev.value)
            } catch (e: Exception) {
                // Telemetry must never break a read.
            }
        }
        return ev
    }

    private fun successDetails(
        ev: Evaluation,
        value: QuonfigValue?,
        reason: EvaluationReason = ev.reason ?: EvaluationReason.STATIC,
    ): EvaluationDetails =
        EvaluationDetails(
            value = value,
            reason = reason,
            ruleIndex = ev.ruleIndex,
            weightedValueIndex = ev.weightedValueIndex,
            variant = buildVariant(reason, ev.ruleIndex, ev.weightedValueIndex),
            configId = ev.configId,
            configType = ev.configType,
            errorCode = null,
        )

    private fun errorDetails(
        ev: Evaluation?,
        code: EvaluationErrorCode,
    ): EvaluationDetails =
        EvaluationDetails(
            value = null,
            reason = EvaluationReason.ERROR,
            ruleIndex = null,
            weightedValueIndex = null,
            variant = "default",
            configId = ev?.configId,
            configType = ev?.configType,
            errorCode = code,
        )

    /**
     * The wire value as its own config type; null when it does not fit. An
     * unknown type tag is carried as raw JSON (forward compatibility).
     */
    private fun coerce(wire: WireValue): QuonfigValue? {
        val v = wire.value ?: return QuonfigValue.Null
        val own =
            when (wire.type) {
                "bool" -> QuonfigValueType.BOOL
                "int" -> QuonfigValueType.INT
                "double" -> QuonfigValueType.DOUBLE
                "string", "log_level" -> QuonfigValueType.STRING
                "duration" -> QuonfigValueType.DURATION
                "string_list" -> QuonfigValueType.STRING_LIST
                "json" -> QuonfigValueType.JSON
                else -> return QuonfigValue.Json(v.toPlain())
            }
        return (typedValue(wire, own) as? TypedRead.Ok)?.value
    }
}

internal sealed class TypedRead {
    class Ok(
        val value: QuonfigValue,
    ) : TypedRead()

    /** The message names the types, never the stored value. */
    class Failed(
        val message: String,
    ) : TypedRead()
}

/**
 * Read a wire value as [type]. No string coercion: a stored `"false"`, `"3"`
 * or `"PT1S"` is a string to every other getter. int <-> double converts only
 * when exact. Mirrors sdk-swift `typedValue` and sdk-go `typed_read.go`.
 */
internal fun typedValue(
    wire: WireValue,
    type: QuonfigValueType,
): TypedRead {
    val v = wire.value ?: JsonValue.Null
    val mismatch = TypedRead.Failed("config has type ${wire.type}, expected ${type.wireName}")
    val malformed = TypedRead.Failed("config has a malformed ${wire.type} value")
    return when (type) {
        QuonfigValueType.BOOL ->
            when {
                wire.type != "bool" -> mismatch
                v is JsonValue.Bool -> TypedRead.Ok(QuonfigValue.Bool(v.value))
                else -> malformed
            }
        QuonfigValueType.STRING ->
            when {
                wire.type != "string" && wire.type != "log_level" -> mismatch
                v is JsonValue.Str -> TypedRead.Ok(QuonfigValue.Str(v.value))
                else -> malformed
            }
        QuonfigValueType.INT ->
            when (wire.type) {
                "int" ->
                    when (v) {
                        is JsonValue.IntV -> TypedRead.Ok(QuonfigValue.IntV(v.value))
                        is JsonValue.Dbl -> safeWholeLong(v.value)?.let { TypedRead.Ok(QuonfigValue.IntV(it)) } ?: malformed
                        else -> malformed
                    }
                "double" -> {
                    val d = doubleOf(v)
                    when {
                        d == null -> malformed
                        else -> safeWholeLong(d)?.let { TypedRead.Ok(QuonfigValue.IntV(it)) } ?: mismatch
                    }
                }
                else -> mismatch
            }
        QuonfigValueType.DOUBLE ->
            when (wire.type) {
                "double" -> doubleOf(v)?.let { TypedRead.Ok(QuonfigValue.Dbl(it)) } ?: malformed
                "int" ->
                    when (v) {
                        is JsonValue.IntV -> TypedRead.Ok(QuonfigValue.Dbl(v.value.toDouble()))
                        is JsonValue.Dbl -> safeWholeLong(v.value)?.let { TypedRead.Ok(QuonfigValue.Dbl(it.toDouble())) } ?: malformed
                        else -> malformed
                    }
                else -> mismatch
            }
        QuonfigValueType.STRING_LIST ->
            when {
                wire.type != "string_list" -> mismatch
                v is JsonValue.Arr && v.value.all { it is JsonValue.Str } ->
                    TypedRead.Ok(QuonfigValue.StrList(v.value.map { (it as JsonValue.Str).value }))
                else -> malformed
            }
        QuonfigValueType.DURATION ->
            when {
                wire.type != "duration" -> mismatch
                v is JsonValue.Str && parseIsoDurationMillis(v.value) != null -> TypedRead.Ok(QuonfigValue.Str(v.value))
                else -> malformed
            }
        QuonfigValueType.JSON ->
            when {
                wire.type != "json" -> mismatch
                // Native JSON only: stringified JSON is rejected loudly (sdk-javascript).
                v is JsonValue.Str || v is JsonValue.Null -> malformed
                else -> TypedRead.Ok(QuonfigValue.Json(v.toPlain()))
            }
    }
}

private fun doubleOf(v: JsonValue): Double? =
    when (v) {
        is JsonValue.Dbl -> v.value
        is JsonValue.IntV -> v.value.toDouble()
        else -> null
    }

/** The OpenFeature `variant` string, byte-for-byte as sdk-javascript `buildVariant`. */
internal fun buildVariant(
    reason: EvaluationReason,
    ruleIndex: Int?,
    weightedValueIndex: Int?,
): String =
    when (reason) {
        EvaluationReason.STATIC -> "static"
        EvaluationReason.TARGETING_MATCH -> "targeting:${ruleIndex ?: 0}"
        EvaluationReason.SPLIT -> "split:${weightedValueIndex ?: 0}"
        EvaluationReason.DEFAULT, EvaluationReason.ERROR -> "default"
    }

/** One WARN per key per client for a failed read. Logs the key and reason, never the value. */
internal class ReadFailureWarnings(
    private val sink: QuonfigLogSink,
) {
    private val warned = ConcurrentHashMap.newKeySet<String>()

    fun warnOnce(
        key: String,
        reason: String,
    ) {
        if (!warned.add(key)) return
        try {
            sink.emit(QuonfigLogLevel.WARN, "[quonfig] read of \"$key\" returned no value; the caller's default applies: $reason")
        } catch (e: Exception) {
            // A failing sink must not break a read.
        }
    }
}

/** The default sink: `android.util.Log`, tag `Quonfig`. */
internal object AndroidLogSink : QuonfigLogSink {
    override fun emit(
        level: QuonfigLogLevel,
        message: String,
    ) {
        when (level) {
            QuonfigLogLevel.TRACE -> android.util.Log.v("Quonfig", message)
            QuonfigLogLevel.DEBUG -> android.util.Log.d("Quonfig", message)
            QuonfigLogLevel.INFO -> android.util.Log.i("Quonfig", message)
            QuonfigLogLevel.WARN -> android.util.Log.w("Quonfig", message)
            // Not Log.wtf: it can kill the host process on some configurations.
            QuonfigLogLevel.ERROR, QuonfigLogLevel.FATAL -> android.util.Log.e("Quonfig", message)
        }
    }
}

/**
 * Runs [cb], logging (class name only, never the message) anything it throws
 * except VM errors such as OutOfMemoryError, which propagate.
 */
private fun runIsolated(
    cb: () -> Unit,
    sink: QuonfigLogSink,
) {
    try {
        cb()
    } catch (e: VirtualMachineError) {
        throw e
    } catch (e: Throwable) {
        try {
            sink.emit(QuonfigLogLevel.WARN, "[quonfig] a change or ready callback threw ${e.javaClass.name}")
        } catch (ignored: Exception) {
            // A failing sink must not break the store.
        }
    }
}
