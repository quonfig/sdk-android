package com.quonfig.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.Executor

/**
 * The `HttpURLConnection` transport's own edges: cancellation that races the
 * blocking task, and redirects (which would carry the SDK key elsewhere).
 */
class UrlConnectionHttpClientTest {
    private lateinit var server: MockWebServer
    private lateinit var other: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        other = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
        other.shutdown()
    }

    /** An executor that only queues, so a test can run the tasks in the worst order. */
    private class QueuingExecutor : Executor {
        val tasks: MutableList<Runnable> = Collections.synchronizedList(mutableListOf())

        override fun execute(command: Runnable) {
            tasks += command
        }

        fun drain() {
            while (true) {
                val next = synchronized(tasks) { if (tasks.isEmpty()) null else tasks.removeAt(0) } ?: return
                next.run()
            }
        }
    }

    // A cancel that lands before the blocking task starts queues disconnect()
    // behind it. disconnect() on an unconnected HttpURLConnection does nothing,
    // so the blocking task must notice the cancel itself and never send the request.
    @Test
    fun cancelBeforeTheBlockingTaskRunsSendsNoRequest() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            val io = QueuingExecutor()
            val client = UrlConnectionHttpClient(executor = io)
            val job = launch(Dispatchers.Default) { client.execute(HttpRequest(server.url("/x").toString(), emptyMap())) }
            while (io.tasks.isEmpty()) Thread.sleep(5)
            job.cancelAndJoin()
            // Queue order is [request, disconnect]: the request task runs first, the worst case.
            assertEquals(2, io.tasks.size)
            io.drain()
            assertEquals("no request reached the server after the caller cancelled", 0, server.requestCount)
        }

    // api-delivery never redirects. Following one would send the Basic auth
    // header (the SDK key) to whatever host the Location names.
    @Test
    fun redirectsAreNotFollowed() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/elsewhere").toString()))
            other.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            val response =
                UrlConnectionHttpClient().execute(
                    HttpRequest(server.url("/x").toString(), mapOf("Authorization" to "Basic secret")),
                )
            assertEquals(302, response.status)
            assertEquals(0, other.requestCount)
            assertTrue(server.requestCount == 1)
        }
}
