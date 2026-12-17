package com.quonfig.android

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The last-known-good cache on disk (plan section 9; sdk-swift `Persistence`
 * behaviour with Android storage). Files only, under
 * `<noBackupFilesDir>/com.quonfig.android/`:
 *
 * - `cache/<sha256(key)>.json`: one record per `(envKey, fingerprint)`,
 *   `{schemaVersion, savedAt, generation, envKey, fingerprint, envelope}`.
 *   An unknown `schemaVersion` or a record that does not decode is discarded.
 * - `index.json`: the keys with `savedAt` and `generation`, least recently
 *   written first. Past [maxCachedContexts] the oldest is evicted.
 *
 * `noBackupFilesDir` is never backed up, so a restored device does not get
 * another device's per-user evaluations; no SharedPreferences, so no
 * `QueuedWork` drain on the main thread. Every write is atomic (temp file,
 * fsync, rename): a process killed mid-write leaves the old file.
 *
 * Saves go through one single-thread [writer] and coalesce per key: a burst
 * for one context writes once, with the newest envelope. [load] reads a
 * pending write first. The reject-older generation watermark applies both to
 * a pending write and to the record on disk. Storage errors are logged once
 * and never thrown; the client keeps serving from memory.
 */
internal class FilePersistenceStore(
    baseDir: File,
    logSink: QuonfigLogSink?,
    private val writer: Executor = SHARED_WRITER,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val maxCachedContexts: Int = MAX_CACHED_CONTEXTS,
) : PersistenceStore {
    val directory: File = File(baseDir, ROOT_DIRECTORY)
    private val cacheDir = File(directory, "cache")
    private val indexFile = File(directory, "index.json")
    private val log: QuonfigLogSink = logSink ?: AndroidLogSink
    private val loggedError = AtomicBoolean(false)
    private val sweptTemps = AtomicBoolean(false)

    /** Guards [pending] and every file operation; a read never sees half a write. */
    private val lock = Any()
    private val pending = HashMap<String, PendingWrite>()

    private class PendingWrite(
        val envelope: EvalEnvelope,
        val envKey: String,
        val fingerprint: String,
    )

    private class IndexEntry(
        val key: String,
        val savedAt: Long,
        val generation: Long,
    )

    override fun load(
        envKey: String,
        fingerprint: String,
    ): EvalEnvelope? {
        val key = cacheKey(envKey, fingerprint)
        synchronized(lock) {
            pending[key]?.let { return it.envelope }
            return try {
                readRecordLocked(key, envKey, fingerprint)
            } catch (e: Exception) {
                logErrorOnce("read", e)
                null
            }
        }
    }

    // Holds the lock across file I/O and fsync, so load() and save() wait behind
    // a slow disk write: call both off the main thread (the client uses ioContext).
    override fun save(
        envelope: EvalEnvelope,
        envKey: String,
        fingerprint: String,
    ) {
        val key = cacheKey(envKey, fingerprint)
        synchronized(lock) {
            val queued = pending[key]
            if (queued != null && isOlder(envelope, queued.envelope)) return
            pending[key] = PendingWrite(envelope, envKey, fingerprint)
            // A write for this key is already queued: it picks up the newest envelope.
            if (queued != null) return
        }
        try {
            writer.execute { writePending(key) }
        } catch (e: RejectedExecutionException) {
            writePending(key)
        }
    }

    /** Write the newest pending envelope for [key], if any. Runs on [writer]. */
    private fun writePending(key: String) {
        synchronized(lock) {
            val p = pending.remove(key) ?: return
            try {
                writeLocked(key, p)
            } catch (e: Exception) {
                logErrorOnce("write", e)
            }
        }
    }

    private fun writeLocked(
        key: String,
        p: PendingWrite,
    ) {
        sweepStaleTempsOnce()
        val file = File(cacheDir, fileName(key))
        val incoming = p.envelope.meta.generation
        // Watermark (sdk-swift Persistence.save): never let an older versioned
        // envelope replace a newer one on disk. Generation 0 carries no order.
        if (incoming > 0) {
            val onDisk = storedGenerationLocked(file)
            if (onDisk != null && onDisk > incoming) return
        }
        if (!cacheDir.isDirectory && !cacheDir.mkdirs()) throw IOException("cannot create the cache directory")
        val savedAt = now()
        val record =
            JsonValue.Obj(
                linkedMapOf(
                    "schemaVersion" to JsonValue.IntV(SCHEMA_VERSION.toLong()),
                    "savedAt" to JsonValue.IntV(savedAt),
                    "generation" to JsonValue.IntV(incoming),
                    "envKey" to JsonValue.Str(p.envKey),
                    "fingerprint" to JsonValue.Str(p.fingerprint),
                    "envelope" to encodeEnvelope(p.envelope),
                ),
            )
        atomicWrite(file, TelemetryJson.write(record).toByteArray(Charsets.UTF_8))

        val entries = readIndexLocked().filter { it.key != key }.toMutableList()
        entries.add(IndexEntry(key, savedAt, incoming))
        while (entries.size > maxCachedContexts) {
            File(cacheDir, fileName(entries.removeAt(0).key)).delete()
        }
        writeIndexLocked(entries)
    }

    /**
     * Delete `*.tmp` files a writer killed mid-write left behind ([atomicWrite]
     * names each one uniquely, so nothing ever overwrites them). Once per
     * store, on the first write. A temp file younger than [STALE_TEMP_MS] may
     * belong to a write in progress in another process, so it is left alone.
     */
    private fun sweepStaleTempsOnce() {
        if (!sweptTemps.compareAndSet(false, true)) return
        val cutoff = now() - STALE_TEMP_MS
        for (dir in listOf(directory, cacheDir)) {
            val temps = dir.listFiles { f -> f.isFile && f.name.endsWith(".tmp") } ?: continue
            for (f in temps) {
                if (f.lastModified() < cutoff) f.delete()
            }
        }
    }

    /** The record for [key], or null; a record that cannot be used is deleted. */
    private fun readRecordLocked(
        key: String,
        envKey: String,
        fingerprint: String,
    ): EvalEnvelope? {
        val file = File(cacheDir, fileName(key))
        if (!file.isFile) return null
        val text = file.readText(Charsets.UTF_8)
        val envelope =
            try {
                val root = JSONObject(text)
                if (root.optInt("schemaVersion", -1) != SCHEMA_VERSION) {
                    null
                } else if (root.optString("envKey") != envKey || root.optString("fingerprint") != fingerprint) {
                    null
                } else {
                    EnvelopeDecoder.decode(root.getJSONObject("envelope")).envelope
                }
            } catch (e: Exception) {
                null
            }
        if (envelope == null) {
            // Unknown schema, another key's record or corrupt: a cold start, never a mis-decode.
            file.delete()
            writeIndexLocked(readIndexLocked().filter { it.key != key })
        }
        return envelope
    }

    /** The generation of the record in [file], or null when there is none readable. */
    private fun storedGenerationLocked(file: File): Long? {
        if (!file.isFile) return null
        return try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            if (root.optInt("schemaVersion", -1) != SCHEMA_VERSION) null else root.optLong("generation", 0)
        } catch (e: Exception) {
            null
        }
    }

    private fun readIndexLocked(): List<IndexEntry> {
        if (!indexFile.isFile) return emptyList()
        return try {
            val arr = JSONObject(indexFile.readText(Charsets.UTF_8)).getJSONArray("entries")
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val key = o.optString("key").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                IndexEntry(key, o.optLong("savedAt", 0), o.optLong("generation", 0))
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun writeIndexLocked(entries: List<IndexEntry>) {
        val json =
            JsonValue.Obj(
                linkedMapOf(
                    "schemaVersion" to JsonValue.IntV(SCHEMA_VERSION.toLong()),
                    "entries" to
                        JsonValue.Arr(
                            entries.map {
                                JsonValue.Obj(
                                    linkedMapOf(
                                        "key" to JsonValue.Str(it.key),
                                        "savedAt" to JsonValue.IntV(it.savedAt),
                                        "generation" to JsonValue.IntV(it.generation),
                                    ),
                                )
                            },
                        ),
                ),
            )
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("cannot create the cache directory")
        atomicWrite(indexFile, TelemetryJson.write(json).toByteArray(Charsets.UTF_8))
    }

    private fun logErrorOnce(
        what: String,
        e: Exception,
    ) {
        if (!loggedError.compareAndSet(false, true)) return
        emitSafely(
            log,
            QuonfigLogLevel.WARN,
            "[quonfig] could not $what the config cache (${e.javaClass.simpleName}); serving from memory." +
                " Further cache errors are not logged.",
        )
    }

    internal companion object {
        const val ROOT_DIRECTORY: String = "com.quonfig.android"
        const val SCHEMA_VERSION: Int = 1

        /** Distinct contexts kept on disk (sdk-swift `defaultMaxCachedContexts`); an internal constant (K7). */
        const val MAX_CACHED_CONTEXTS: Int = 10

        /** A temp file older than this is an orphan from a killed writer, not a write in progress. */
        const val STALE_TEMP_MS: Long = 60_000

        /** One daemon writer thread for every store in the process; it exits when idle. */
        val SHARED_WRITER: Executor by lazy {
            ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
                Thread(r, "quonfig-cache-writer").apply { isDaemon = true }
            }.apply { allowCoreThreadTimeOut(true) }
        }

        fun cacheKey(
            envKey: String,
            fingerprint: String,
        ): String = "$envKey::$fingerprint"

        fun fileName(key: String): String = sha256Hex(key.toByteArray(Charsets.UTF_8)) + ".json"

        /** Whether [incoming] is a versioned envelope strictly older than [current]. */
        fun isOlder(
            incoming: EvalEnvelope,
            current: EvalEnvelope,
        ): Boolean = incoming.meta.generation > 0 && current.meta.generation > incoming.meta.generation

        /**
         * Write [bytes] to [target] atomically (`android.util.AtomicFile`
         * semantics): a uniquely named temp file beside it, fsync, then rename
         * over the target. The temp name is unique so two processes never share one.
         */
        fun atomicWrite(
            target: File,
            bytes: ByteArray,
        ) {
            val tmp = File(target.parentFile, "${target.name}.${UUID.randomUUID().toString().take(8)}.tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
                if (!tmp.renameTo(target)) throw IOException("rename failed")
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }

        /** The envelope in its wire shape, so [EnvelopeDecoder] reads it back. */
        fun encodeEnvelope(e: EvalEnvelope): JsonValue {
            val evaluations = LinkedHashMap<String, JsonValue>()
            for ((key, ev) in e.evaluations) {
                val wire = linkedMapOf<String, JsonValue>("type" to JsonValue.Str(ev.value.type))
                ev.value.value?.let { wire["value"] = it }
                val o =
                    linkedMapOf(
                        "value" to JsonValue.Obj(wire),
                        "configId" to JsonValue.Str(ev.configId),
                        "configType" to JsonValue.Str(ev.configType),
                        "valueType" to JsonValue.Str(ev.valueType),
                    )
                ev.reason?.let { o["reason"] = JsonValue.Str(it.name) }
                ev.ruleIndex?.let { o["ruleIndex"] = JsonValue.IntV(it.toLong()) }
                ev.weightedValueIndex?.let { o["weightedValueIndex"] = JsonValue.IntV(it.toLong()) }
                evaluations[key] = JsonValue.Obj(o)
            }
            val meta =
                linkedMapOf(
                    "version" to JsonValue.Str(e.meta.version),
                    "environment" to JsonValue.Str(e.meta.environment),
                    "generation" to JsonValue.IntV(e.meta.generation),
                )
            e.meta.workspaceId?.let { meta["workspaceId"] = JsonValue.Str(it) }
            return JsonValue.Obj(linkedMapOf("evaluations" to JsonValue.Obj(evaluations), "meta" to JsonValue.Obj(meta)))
        }
    }
}
