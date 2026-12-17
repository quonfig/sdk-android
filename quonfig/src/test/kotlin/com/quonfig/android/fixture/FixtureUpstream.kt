package com.quonfig.android.fixture

import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * One real api-delivery process in fixture mode (`FIXTURE_DIR`; no Gitea, no
 * Postgres), serving the ITD `data/integration-tests` workspace at a pinned
 * `Meta.generation`. Same pattern as sdk-java's `FailoverChaosTest`.
 */
internal class FixtureUpstream private constructor(
    private val process: Process,
    val port: Int,
) : AutoCloseable {
    val url: String get() = "http://127.0.0.1:$port"

    override fun close() {
        process.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
    }

    companion object {
        /** Set by `-PfixtureRun=1` (CI job `Fixture api-delivery (JVM)`); every other run skips the suite. */
        val enabled: Boolean get() = System.getProperty("quonfig.fixtureRun") == "1"

        private val apiDeliveryDir: File by lazy {
            File(System.getProperty("quonfig.apiDeliveryDir") ?: error("quonfig.apiDeliveryDir is not set"))
        }

        private val itdDir: File by lazy {
            File(System.getProperty("quonfig.itdDir") ?: error("quonfig.itdDir is not set"))
        }

        /** The server binary: `-PapiDeliveryBin`, else built once from the checkout (GOWORK=off). */
        val binary: File by lazy {
            System.getProperty("quonfig.apiDeliveryBin")?.takeIf { it.isNotBlank() }?.let { return@lazy File(it) }
            val out = File.createTempFile("api-delivery-fixture", "")
            out.delete()
            val build =
                ProcessBuilder("go", "build", "-o", out.path, "./cmd/server")
                    .directory(apiDeliveryDir)
                    .redirectErrorStream(true)
                    .apply { environment()["GOWORK"] = "off" }
                    .start()
            val log = build.inputStream.bufferedReader().readText()
            check(build.waitFor() == 0) { "go build api-delivery failed:\n$log" }
            out
        }

        fun start(generation: Int? = null): FixtureUpstream {
            val fixtureDir = File(itdDir, "data/integration-tests")
            val keys = File(apiDeliveryDir, "testdata/fixture-sdk-keys.json")
            check(fixtureDir.isDirectory) { "ITD fixtures not found at $fixtureDir" }
            check(keys.isFile) { "fixture SDK keys not found at $keys" }
            val port = ServerSocket(0).use { it.localPort }
            // The server log goes to a file (the CI job uploads build/fixture-logs on failure).
            val logDir = File(System.getProperty("quonfig.fixtureLogDir") ?: System.getProperty("java.io.tmpdir")).apply { mkdirs() }
            val pb =
                ProcessBuilder(binary.path)
                    .redirectErrorStream(true)
                    .redirectOutput(File(logDir, "api-delivery-$port-gen${generation ?: 0}.log"))
            pb.environment().apply {
                put("PORT", port.toString())
                put("FIXTURE_DIR", fixtureDir.path)
                put("SDK_KEYS_FILE", keys.path)
                put("QUONFIG_ENVIRONMENT", "development")
                if (generation != null) put("FIXTURE_GENERATION", generation.toString())
            }
            val process = pb.start()
            val upstream = FixtureUpstream(process, port)
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline) {
                check(process.isAlive) { "api-delivery exited early (gen=$generation)" }
                val up =
                    try {
                        Socket("127.0.0.1", port).use { true }
                    } catch (e: Exception) {
                        false
                    }
                if (up) return upstream
                Thread.sleep(50)
            }
            upstream.close()
            error("api-delivery did not listen on :$port within 15s")
        }
    }
}
