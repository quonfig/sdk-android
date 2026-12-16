package com.quonfig.sample

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A tiny HTTP server on 127.0.0.1 that stands in for api-delivery and
 * api-telemetry, so the sample runs with no SDK key and no network (the Swift
 * test-swift `FixtureServer` pattern).
 *
 * - `GET /api/v2/configs/eval-with-context/<ctx>` returns an envelope for the
 *   `user.key` in the context: `alice` and `bob` get different values, so
 *   `updateContext` shows a visible change. `rate-limit` moves on every
 *   request and each response has a fresh ETag, so polling shows a change too.
 * - `POST /api/v1/telemetry/` is accepted and counted.
 *
 * Demo scaffolding, not production code: it reads just enough HTTP to answer
 * the SDK and closes each connection.
 */
internal class FixtureServer {
    private var socket: ServerSocket? = null
    private val ticks = AtomicInteger(0)
    private val telemetry = AtomicInteger(0)

    @Volatile
    var port: Int = 0
        private set

    /** Telemetry POSTs received so far. */
    val telemetryPosts: Int get() = telemetry.get()

    /** Bind to a free loopback port and start answering; returns the port. Call off the main thread. */
    fun start(): Int {
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        socket = s
        port = s.localPort
        thread(name = "quonfig-sample-fixture", isDaemon = true) {
            while (!s.isClosed) {
                val conn =
                    try {
                        s.accept()
                    } catch (e: SocketException) {
                        break
                    }
                thread(name = "quonfig-sample-fixture-conn", isDaemon = true) { serve(conn) }
            }
        }
        return port
    }

    fun stop() {
        socket?.close()
    }

    private fun serve(conn: Socket) {
        conn.use { c ->
            try {
                c.soTimeout = 10_000
                val input = BufferedInputStream(c.getInputStream())
                val requestLine = readLine(input) ?: return
                var contentLength = 0
                while (true) {
                    val header = readLine(input) ?: return
                    if (header.isEmpty()) break
                    val colon = header.indexOf(':')
                    if (colon > 0 && header.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) {
                        contentLength = header.substring(colon + 1).trim().toIntOrNull() ?: 0
                    }
                }
                repeat(contentLength) { if (input.read() < 0) return }

                val parts = requestLine.split(' ')
                val method = parts.getOrNull(0).orEmpty()
                val path = parts.getOrNull(1).orEmpty()
                val response =
                    when {
                        method == "GET" && path.startsWith(EVAL_PREFIX) -> {
                            val tick = ticks.incrementAndGet()
                            httpResponse(200, "OK", envelopeFor(userKeyFromPath(path), tick), "ETag: \"fixture-$tick\"\r\n")
                        }
                        method == "POST" && path.startsWith("/api/v1/telemetry") -> {
                            telemetry.incrementAndGet()
                            httpResponse(200, "OK", "{}")
                        }
                        else -> httpResponse(404, "Not Found", "{}")
                    }
                c.getOutputStream().apply {
                    write(response)
                    flush()
                }
            } catch (e: java.io.IOException) {
                // The client went away; nothing to answer.
            }
        }
    }

    companion object {
        private const val EVAL_PREFIX = "/api/v2/configs/eval-with-context/"

        /** The `user.key` of the context the SDK put in an eval path, or null. */
        fun userKeyFromPath(path: String): String? {
            if (!path.startsWith(EVAL_PREFIX)) return null
            val segment = URLDecoder.decode(path.removePrefix(EVAL_PREFIX).substringBefore('?'), "UTF-8")
            val json = base64UrlDecode(segment) ?: return null
            return try {
                JSONObject(String(json, Charsets.UTF_8)).optJSONObject("user")?.optString("key")?.takeIf { it.isNotEmpty() }
            } catch (e: org.json.JSONException) {
                null
            }
        }

        /** The envelope served to [userKey] on request number [tick]. */
        fun envelopeFor(
            userKey: String?,
            tick: Int,
        ): String {
            val bob = userKey == SampleUser.BOB.key
            val evaluations =
                JSONObject()
                    .put(SampleFlags.NEW_CHECKOUT, entry("bool", !bob, "feature_flag", "c-new-checkout", "TARGETING_MATCH"))
                    .put(
                        SampleFlags.BUTTON_COLOR,
                        entry("string", if (bob) "purple" else "green", "config", "c-button-color", "TARGETING_MATCH"),
                    ).put(SampleFlags.RATE_LIMIT, entry("int", 250 + tick, "config", "c-rate-limit", "STATIC"))
                    .put(
                        SampleFlags.PRICING,
                        entry(
                            "json",
                            JSONObject().put("currency", "USD").put("tiers", JSONArray(listOf(9, 29, 99))),
                            "config",
                            "c-pricing",
                            "STATIC",
                        ),
                    ).put(
                        SampleFlags.LOG_LEVEL,
                        entry("log_level", if (bob) "WARN" else "DEBUG", "config", "c-log-level", "TARGETING_MATCH"),
                    )
            return JSONObject()
                .put("evaluations", evaluations)
                .put("meta", JSONObject().put("version", "fixture-$tick").put("environment", "development"))
                .toString()
        }

        private fun entry(
            type: String,
            value: Any,
            configType: String,
            configId: String,
            reason: String,
        ): JSONObject =
            JSONObject()
                .put("value", JSONObject().put("type", type).put("value", value))
                .put("configId", configId)
                .put("configType", configType)
                .put("valueType", type)
                .put("reason", reason)
                .apply { if (reason == "TARGETING_MATCH") put("ruleIndex", 0) }

        private fun httpResponse(
            status: Int,
            text: String,
            body: String,
            extraHeaders: String = "",
        ): ByteArray {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val head =
                "HTTP/1.1 $status $text\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n" +
                    extraHeaders + "Connection: close\r\n\r\n"
            return head.toByteArray(Charsets.US_ASCII) + bytes
        }

        private fun readLine(input: InputStream): String? {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (out.size() == 0) null else out.toString("ISO-8859-1")
                if (b == '\n'.code) break
                if (b != '\r'.code) out.write(b)
            }
            return out.toString("ISO-8859-1")
        }

        /** base64url (padding optional). java.util.Base64 needs API 26; minSdk is 24. */
        private fun base64UrlDecode(s: String): ByteArray? {
            val out = ByteArrayOutputStream()
            var buffer = 0
            var bits = 0
            for (ch in s) {
                if (ch == '=') break
                val v =
                    when (ch) {
                        in 'A'..'Z' -> ch - 'A'
                        in 'a'..'z' -> ch - 'a' + 26
                        in '0'..'9' -> ch - '0' + 52
                        '-' -> 62
                        '_' -> 63
                        else -> return null
                    }
                buffer = (buffer shl 6) or v
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out.write((buffer shr bits) and 0xFF)
                }
            }
            return out.toByteArray()
        }
    }
}
