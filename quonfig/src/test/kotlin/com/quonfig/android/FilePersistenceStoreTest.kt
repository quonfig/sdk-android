package com.quonfig.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The last-known-good file store under `noBackupFilesDir` (plan section 9,
 * TDD step 10): atomic writes, schemaVersion, LRU cap, generation watermark,
 * a coalescing single-thread writer, and storage errors that never escape.
 */
class FilePersistenceStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val envKey = Quonfig.envKey(testOptions())

    private fun env(
        who: String,
        generation: Long,
    ): EvalEnvelope = ContextRoutingClient.whoEnvelope(who, generation)

    private fun store(
        base: File,
        writer: java.util.concurrent.Executor = DirectExecutor(),
        logs: QuonfigLogSink = CapturingLogSink(),
        now: () -> Long = { 1_700_000_000_000 },
    ): FilePersistenceStore = FilePersistenceStore(base, logs, writer = writer, now = now)

    private fun cacheFiles(base: File): List<File> =
        File(File(base, "com.quonfig.android"), "cache").listFiles()?.filter { it.name.endsWith(".json") } ?: emptyList()

    @Test
    fun aSavedEnvelopeLoadsInANewInstance() {
        val base = tmp.newFolder()
        store(base).save(env("alice", 10), envKey, "fp-a")
        val loaded = store(base).load(envKey, "fp-a")
        assertEquals(env("alice", 10), loaded)
        assertNull(store(base).load(envKey, "fp-other"))
    }

    @Test
    fun filesLiveUnderOneDirectoryAndNeverHoldTheSdkKey() {
        val base = tmp.newFolder()
        store(base).save(env("alice", 10), envKey, "fp-a")
        val root = File(base, "com.quonfig.android")
        assertTrue(File(root, "index.json").isFile)
        assertEquals(1, cacheFiles(base).size)
        for (f in root.walkTopDown().filter { it.isFile }) {
            assertFalse(f.name.contains(TEST_SDK_KEY))
            assertFalse(f.readText().contains(TEST_SDK_KEY))
        }
    }

    @Test
    fun theRecordCarriesSchemaVersionSavedAtAndGeneration() {
        val base = tmp.newFolder()
        store(base, now = { 1234 }).save(env("alice", 42), envKey, "fp-a")
        val record = JSONObject(cacheFiles(base).single().readText())
        assertEquals(1, record.getInt("schemaVersion"))
        assertEquals(1234L, record.getLong("savedAt"))
        assertEquals(42L, record.getLong("generation"))
        assertTrue(record.has("envelope"))
    }

    @Test
    fun anUnknownSchemaVersionIsDiscarded() {
        val base = tmp.newFolder()
        store(base).save(env("alice", 10), envKey, "fp-a")
        val f = cacheFiles(base).single()
        f.writeText(JSONObject(f.readText()).put("schemaVersion", 2).toString())
        assertNull(store(base).load(envKey, "fp-a"))
        assertFalse(f.exists())
    }

    @Test
    fun aCorruptRecordIsDiscarded() {
        val base = tmp.newFolder()
        store(base).save(env("alice", 10), envKey, "fp-a")
        val f = cacheFiles(base).single()
        f.writeText("{\"schemaVersion\":1,\"envelope\":")
        assertNull(store(base).load(envKey, "fp-a"))
        assertFalse(f.exists())
    }

    @Test
    fun writesAreAtomicSoAKilledWriteLeavesTheOldRecord() {
        val base = tmp.newFolder()
        val s = store(base)
        s.save(env("alice", 10), envKey, "fp-a")
        // No temp file survives a completed write.
        val root = File(base, "com.quonfig.android")
        assertTrue(root.walkTopDown().none { it.name.endsWith(".tmp") })
        // A process killed mid-write leaves only a half-written temp beside the old record.
        val target = cacheFiles(base).single()
        File(target.parentFile, target.name + ".deadbeef.tmp").writeText("{\"schemaVersion\":1,\"gen")
        assertEquals(env("alice", 10), store(base).load(envKey, "fp-a"))
    }

    @Test
    fun theCacheKeepsTheTenMostRecentlyWrittenContexts() {
        val base = tmp.newFolder()
        var t = 0L
        val s = store(base, now = { ++t })
        for (i in 0..9) s.save(env("u$i", 10), envKey, "fp-$i")
        // Re-writing u0 makes it the most recent, so u1 is the oldest.
        s.save(env("u0", 11), envKey, "fp-0")
        s.save(env("u10", 10), envKey, "fp-10")
        assertEquals(10, cacheFiles(base).size)
        assertNull(s.load(envKey, "fp-1"))
        assertEquals(env("u0", 11), s.load(envKey, "fp-0"))
        assertEquals(env("u10", 10), s.load(envKey, "fp-10"))
        val index = JSONObject(File(File(base, "com.quonfig.android"), "index.json").readText())
        assertEquals(10, index.getJSONArray("entries").length())
    }

    @Test
    fun anOlderGenerationNeverOverwritesANewerOne() {
        val base = tmp.newFolder()
        val s = store(base)
        s.save(env("alice", 10), envKey, "fp-a")
        s.save(env("alice-stale", 5), envKey, "fp-a")
        assertEquals(env("alice", 10), store(base).load(envKey, "fp-a"))
        // An unversioned (generation 0) envelope carries no order and is allowed through.
        s.save(env("alice-unversioned", 0), envKey, "fp-a")
        assertEquals(env("alice-unversioned", 0), store(base).load(envKey, "fp-a"))
    }

    @Test
    fun aBurstOfWritesForOneKeyCoalescesAndReadsSeeThePendingWrite() {
        val base = tmp.newFolder()
        val writer = QueueExecutor()
        val s = store(base, writer = writer)
        s.save(env("alice", 1), envKey, "fp-a")
        s.save(env("alice", 2), envKey, "fp-a")
        s.save(env("alice", 3), envKey, "fp-a")
        assertEquals(1, writer.size)
        // Nothing on disk yet, but a read returns the pending write.
        assertTrue(cacheFiles(base).isEmpty())
        assertEquals(env("alice", 3), s.load(envKey, "fp-a"))
        writer.drain()
        assertEquals(env("alice", 3), store(base).load(envKey, "fp-a"))
    }

    @Test
    fun aPendingNewerGenerationIsNotReplacedByAnOlderOne() {
        val base = tmp.newFolder()
        val writer = QueueExecutor()
        val s = store(base, writer = writer)
        s.save(env("alice", 10), envKey, "fp-a")
        s.save(env("alice-stale", 5), envKey, "fp-a")
        assertEquals(env("alice", 10), s.load(envKey, "fp-a"))
        writer.drain()
        assertEquals(env("alice", 10), store(base).load(envKey, "fp-a"))
    }

    @Test
    fun storageErrorsAreLoggedOnceAndNeverThrown() {
        // The base "directory" is a file, so nothing can be created under it.
        val base = tmp.newFile()
        val logs = CapturingLogSink()
        val s = store(base, logs = logs)
        s.save(env("alice", 10), envKey, "fp-a")
        s.save(env("bob", 10), envKey, "fp-b")
        assertNull(store(base).load(envKey, "fp-b"))
        assertEquals(1, logs.count(QuonfigLogLevel.WARN, "config cache"))
    }

    @Test
    fun anEnvelopeRoundTripsEveryValueShape() {
        val base = tmp.newFolder()
        val evaluations =
            mapOf(
                "b" to eval("bool", JsonValue.Bool(true), reason = EvaluationReason.TARGETING_MATCH, ruleIndex = 2),
                "i" to eval("int", JsonValue.IntV(Long.MAX_VALUE)),
                "d" to eval("double", JsonValue.Dbl(1.5), weightedValueIndex = 1),
                "s" to eval("string", JsonValue.Str("a \"quoted\" é line\n")),
                "l" to eval("string_list", JsonValue.Arr(listOf(JsonValue.Str("x"), JsonValue.Str("y")))),
                "j" to eval("json", JsonValue.Obj(mapOf("n" to JsonValue.Null, "a" to JsonValue.Arr(emptyList())))),
                "none" to eval("bool", null),
            )
        val envelope = EvalEnvelope(evaluations, EvalMeta("v1", "production", workspaceId = "ws", generation = 7))
        store(base).save(envelope, envKey, "fp-a")
        val loaded = store(base).load(envKey, "fp-a")
        assertNotNull(loaded)
        assertEquals(envelope, loaded)
    }

    @Test
    fun staleTempFilesFromAKilledWriterAreRemovedOnTheNextWrite() {
        val base = tmp.newFolder()
        val now = 1_700_000_000_000
        val root = File(base, "com.quonfig.android")
        val cache = File(root, "cache").apply { mkdirs() }
        // A writer killed mid-write leaves its uniquely named temp file behind.
        val staleRecord = File(cache, "abc.json.1a2b3c4d.tmp").apply { writeText("partial") }
        val staleIndex = File(root, "index.json.5e6f7a8b.tmp").apply { writeText("partial") }
        staleRecord.setLastModified(now - 120_000)
        staleIndex.setLastModified(now - 120_000)
        // A temp file this young may belong to a write in progress in another process.
        val fresh = File(cache, "def.json.9c0d1e2f.tmp").apply { writeText("in progress") }
        fresh.setLastModified(now - 1_000)
        val unrelated = File(cache, "notes.txt").apply { writeText("keep") }
        unrelated.setLastModified(now - 120_000)

        store(base, now = { now }).save(env("alice", 10), envKey, "fp-a")

        assertFalse("stale record temp removed", staleRecord.exists())
        assertFalse("stale index temp removed", staleIndex.exists())
        assertTrue("a young temp file is left alone", fresh.exists())
        assertTrue("only *.tmp files are swept", unrelated.exists())
        assertEquals(env("alice", 10), store(base).load(envKey, "fp-a"))
    }
}
