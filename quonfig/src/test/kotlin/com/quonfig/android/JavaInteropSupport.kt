package com.quonfig.android

import com.quonfig.android.ScriptedHttpClient.Step
import kotlinx.coroutines.runBlocking

/** Builds a ready client for `JavaInteropTest.java`, which cannot call the internal `make` seam. */
object JavaInteropSupport {
    private fun entry(
        key: String,
        type: String,
        value: String,
    ) = """"$key":{"value":{"type":"$type","value":$value},"configId":"c-$key","configType":"config",""" +
        """"valueType":"$type","reason":"STATIC"}"""

    val BODY: String =
        "{\"evaluations\":{" +
            listOf(
                entry("flag", "bool", "true"),
                entry("count", "int", "42"),
                entry("ratio", "double", "0.5"),
                entry("name", "string", "\"quonfig\""),
                entry("tags", "string_list", "[\"a\",\"b\"]"),
                entry("ttl", "duration", "\"PT1.5S\""),
                entry("blob", "json", "{\"k\":1}"),
                entry("log-level.app", "log_level", "\"WARN\""),
            ).joinToString(",") +
            "},\"meta\":{\"version\":\"1\",\"environment\":\"production\"}}"

    /** A ready client serving [BODY], polling off, callbacks run on the calling thread. */
    @JvmStatic
    fun readyClient(context: QuonfigContext): Quonfig =
        runBlocking {
            val logs = CapturingLogSink()
            Quonfig.make(
                options = testOptions(logs),
                context = context,
                loader =
                    Loader(
                        TEST_SDK_KEY,
                        context,
                        listOf(TEST_PRIMARY),
                        client = HandlerHttpClient { _, _ -> Step.Respond(200, BODY) },
                        userAgent = "test",
                        logSink = logs,
                    ),
                persistence = null,
                callbackExecutor = DirectExecutor(),
            )
        }
}
