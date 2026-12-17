package com.quonfig.android

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import java.io.File
import java.util.concurrent.Executor

/**
 * Runs in its own process (`:cachewriter`, androidTest manifest). On bind it
 * rewrites one cache record in a tight loop with a rising generation, through
 * the real [FilePersistenceStore], and records its pid and progress in
 * [progressFile] so [KilledWriterTest] can kill it mid-write.
 */
class CacheWriterService : Service() {
    override fun onBind(intent: Intent?): IBinder {
        val baseDir = noBackupFilesDir
        val progress = progressFile(filesDir)
        Thread {
            // Synchronous writer: each save is one complete atomic write on this thread.
            val store = FilePersistenceStore(baseDir, null, writer = Executor { it.run() })
            val base = bigEnvelope()
            // Continue above whatever an earlier (killed) writer left, so the watermark never skips a write.
            var generation = (store.load(ENV_KEY, FINGERPRINT)?.meta?.generation ?: 0L) + 1
            while (true) {
                store.save(base.copy(meta = base.meta.copy(generation = generation)), ENV_KEY, FINGERPRINT)
                val tmp = File(progress.path + ".tmp")
                tmp.writeText("${Process.myPid()} $generation")
                tmp.renameTo(progress)
                generation++
            }
        }.apply {
            isDaemon = true
            start()
        }
        return android.os.Binder()
    }

    internal companion object {
        const val ENV_KEY = "killed-writer-env"
        const val FINGERPRINT = "killed-writer-fp"

        fun progressFile(filesDir: File): File = File(filesDir, "cache-writer-progress")

        /** About 300KB on disk, so a kill often lands inside a write. */
        fun bigEnvelope(): EvalEnvelope {
            val sb = StringBuilder("""{"evaluations":{""")
            for (i in 0 until 2000) {
                if (i > 0) sb.append(',')
                sb.append(
                    """"key.$i":{"value":{"type":"string","value":"value-$i-padding-padding-padding"},""" +
                        """"configId":"c$i","configType":"config","valueType":"string","reason":"STATIC"}""",
                )
            }
            sb.append("""},"meta":{"version":"v1","environment":"production","generation":1}}""")
            return EnvelopeDecoder.decode(sb.toString()).envelope
        }
    }
}
