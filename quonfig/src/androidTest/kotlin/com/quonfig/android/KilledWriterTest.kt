package com.quonfig.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.random.Random

/**
 * A cache write interrupted by process death leaves a readable record (plan
 * section 11): the writer process is killed with SIGKILL while it rewrites a
 * large record in a loop, then this process reads the record back.
 */
@RunWith(AndroidJUnit4::class)
class KilledWriterTest {
    @Test
    fun aWriteInterruptedByProcessDeathLeavesAReadableRecord() {
        val ctx = targetContext
        val progress = CacheWriterService.progressFile(ctx.filesDir)
        File(sdkDir(), "cache").deleteRecursively()
        var midWriteKills = 0
        var lastGeneration = 0L
        var rounds = 0
        // At least MIN_ROUNDS kills, and keep going (up to MAX_ROUNDS) until one
        // lands inside a write, so the test always exercises the atomic rename.
        while (rounds < MIN_ROUNDS || (midWriteKills == 0 && rounds < MAX_ROUNDS)) {
            val round = rounds++
            progress.delete()
            val connection =
                object : ServiceConnection {
                    override fun onServiceConnected(
                        name: ComponentName?,
                        service: IBinder?,
                    ) {}

                    override fun onServiceDisconnected(name: ComponentName?) {}
                }
            assertTrue(ctx.bindService(Intent(ctx, CacheWriterService::class.java), connection, Context.BIND_AUTO_CREATE))

            // Let a few complete records land, then kill the writer while it is mid-loop.
            eventually("round $round: the writer to finish records", timeoutMs = 30_000) { generationOf(progress) > lastGeneration + 2 }
            val pid =
                progress
                    .readText()
                    .trim()
                    .split(' ')[0]
                    .toInt()
            assertTrue("the writer runs in its own process", pid != Process.myPid())
            // Unbind first so the system does not restart the service after the kill;
            // the writer thread keeps looping until the SIGKILL.
            ctx.unbindService(connection)
            // Vary where in the write loop the kill lands.
            Thread.sleep(Random.nextLong(0, 50))
            Process.killProcess(pid)
            eventually("round $round: the writer process to die") { !File("/proc/$pid").exists() }

            // A temp file left behind means the kill landed inside a write.
            val temps = File(sdkDir(), "cache").listFiles { f -> f.name.endsWith(".tmp") }.orEmpty()
            if (temps.isNotEmpty()) midWriteKills++
            temps.forEach { it.delete() }

            val envelope = FilePersistenceStore(ctx.noBackupFilesDir, null).load(CacheWriterService.ENV_KEY, CacheWriterService.FINGERPRINT)
            assertNotNull("round $round: the record survived the kill", envelope)
            assertTrue("round $round: a complete record", envelope!!.evaluations.size == 2000)
            assertTrue("round $round: the newest complete record or later", envelope.meta.generation > lastGeneration)
            lastGeneration = envelope.meta.generation
        }
        android.util.Log.i("QuonfigSmoke", "writer killed $rounds times; $midWriteKills inside a write (temp file left)")
        progress.delete()
        assertTrue("at least one of $rounds kills landed inside a write", midWriteKills >= 1)
    }

    private companion object {
        const val MIN_ROUNDS = 5
        const val MAX_ROUNDS = 20
    }

    private fun generationOf(progress: File): Long =
        try {
            progress
                .readText()
                .trim()
                .split(' ')
                .getOrNull(1)
                ?.toLong() ?: 0
        } catch (e: Exception) {
            0
        }
}
