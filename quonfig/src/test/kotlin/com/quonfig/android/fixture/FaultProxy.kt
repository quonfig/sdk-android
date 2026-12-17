package com.quonfig.android.fixture

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * A TCP proxy in front of one api-delivery upstream, standing in for the ITD
 * chaos rig's toxiproxy (plan section 11): it passes traffic, refuses
 * connections (nothing listens), accepts and never answers (hang), or delays
 * each new connection. Changing the mode drops the connections it holds, so a
 * pooled keep-alive connection cannot bypass the fault.
 */
internal class FaultProxy(
    private val upstreamPort: Int,
) : AutoCloseable {
    private enum class Mode { PASS, REFUSE, HANG }

    @Volatile private var mode = Mode.PASS

    @Volatile private var delayMs = 0L

    @Volatile private var closed = false
    private var server: ServerSocket? = null
    private val open: MutableSet<Socket> = Collections.synchronizedSet(HashSet())

    /** Connections accepted since start, in any mode. */
    val accepted = AtomicInteger()

    val port: Int

    init {
        val s = bind(0)
        port = s.localPort
        listen(s)
    }

    val url: String get() = "http://127.0.0.1:$port"

    /** Forward traffic, after [delayMillis] per new connection. */
    @Synchronized
    fun pass(delayMillis: Long = 0) {
        delayMs = delayMillis
        mode = Mode.PASS
        dropConnections()
        if (server == null) listen(bind(port))
    }

    /** Close the listener: connections are refused. */
    @Synchronized
    fun refuse() {
        mode = Mode.REFUSE
        server?.close()
        server = null
        dropConnections()
    }

    /** Accept connections and never answer. */
    @Synchronized
    fun hang() {
        mode = Mode.HANG
        dropConnections()
        if (server == null) listen(bind(port))
    }

    override fun close() {
        closed = true
        synchronized(this) {
            server?.close()
            server = null
        }
        dropConnections()
    }

    private fun bind(p: Int): ServerSocket =
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("127.0.0.1", p))
        }

    private fun listen(s: ServerSocket) {
        server = s
        thread("fault-proxy-accept-$port") {
            while (!closed && !s.isClosed) {
                val client =
                    try {
                        s.accept()
                    } catch (e: Exception) {
                        break
                    }
                accepted.incrementAndGet()
                open += client
                thread("fault-proxy-conn-$port") { handle(client) }
            }
        }
    }

    private fun handle(client: Socket) {
        try {
            if (mode == Mode.HANG) return // held open until the mode changes or the proxy closes
            val delay = delayMs
            if (delay > 0) Thread.sleep(delay)
            val upstream = Socket("127.0.0.1", upstreamPort)
            open += upstream
            thread("fault-proxy-up-$port") { pipe(upstream.getInputStream(), client.getOutputStream(), client, upstream) }
            pipe(client.getInputStream(), upstream.getOutputStream(), client, upstream)
        } catch (e: Exception) {
            closeQuietly(client)
        }
    }

    private fun pipe(
        from: InputStream,
        to: OutputStream,
        a: Socket,
        b: Socket,
    ) {
        try {
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = from.read(buf)
                if (n < 0) break
                to.write(buf, 0, n)
                to.flush()
            }
        } catch (e: Exception) {
            // Either side closed.
        } finally {
            closeQuietly(a)
            closeQuietly(b)
        }
    }

    private fun dropConnections() {
        val all = synchronized(open) { open.toList().also { open.clear() } }
        all.forEach(::closeQuietly)
    }

    private fun closeQuietly(s: Socket) {
        open -= s
        try {
            s.close()
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun thread(
        name: String,
        body: () -> Unit,
    ) = Thread(body, name).apply {
        isDaemon = true
        start()
    }
}
