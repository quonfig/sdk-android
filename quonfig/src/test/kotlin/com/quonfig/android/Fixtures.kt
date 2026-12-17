package com.quonfig.android

import java.io.File

/** Test fixtures under `src/test/resources/fixtures/`, and the sibling ITD checkout. */
object Fixtures {
    fun text(name: String): String {
        val stream =
            Fixtures::class.java.classLoader!!.getResourceAsStream("fixtures/$name")
                ?: error("missing fixture: fixtures/$name")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    /**
     * The integration-test-data checkout (`-PitdDir`, default `../integration-test-data`).
     * Null when absent locally; on CI an absent checkout is a failure, not a skip.
     */
    fun itdDir(): File? {
        val dir = System.getProperty("quonfig.itdDir")?.let(::File)
        if (dir != null && File(dir, "tests").isDirectory) return dir
        check(System.getenv("CI") == null) { "integration-test-data not found at $dir; CI must check it out beside sdk-android" }
        return null
    }
}
