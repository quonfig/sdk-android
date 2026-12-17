package com.quonfig.android

import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executor

// Java-friendly callback types (plan section 3). Every public callback is a
// `fun interface`, so Java lambdas and Kotlin lambdas both fit; a plain Kotlin
// function type would show up in Java as `Function0`.

/** Called after the resolved config changes. Runs on the main thread. */
public fun interface QuonfigChangeListener {
    public fun onChange()
}

/**
 * The outcome of `Quonfig.initializeAsync`: the client, or the init error
 * (exactly one is non-null). Runs on the main thread.
 */
public fun interface QuonfigInitCallback {
    public fun onResult(
        client: Quonfig?,
        error: QuonfigInitException?,
    )
}

/** Called once the client is ready (a config from the network or the cache). Runs on the main thread. */
public fun interface QuonfigReadyCallback {
    public fun onReady()
}

/** Called when an async operation ends: [error] is null on success. Runs on the main thread. */
public fun interface QuonfigCompletionCallback {
    public fun onComplete(error: Throwable?)
}

/** Extra request headers, called for every request (proxy tokens rotate). */
public fun interface QuonfigHeadersProvider {
    public fun headers(): Map<String, String>
}

/**
 * A change subscription. [close] unsubscribes and is idempotent. Unlike
 * sdk-swift, dropping the object does not unsubscribe (JVM finalization is
 * unreliable): close it, or use `changes` inside a lifecycle-aware scope.
 */
public fun interface QuonfigSubscription : AutoCloseable {
    override fun close()
}

/** Cancels a pending async call: its callback is not called afterwards. Idempotent. */
public fun interface QuonfigCancellable {
    public fun cancel()
}

/** Posts callbacks to the main thread, in order (LaunchDarkly and Statsig do the same). */
internal object MainThreadExecutor : Executor {
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    override fun execute(command: Runnable) {
        handler.post(command)
    }
}
