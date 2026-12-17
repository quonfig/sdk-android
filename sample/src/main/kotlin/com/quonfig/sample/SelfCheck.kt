package com.quonfig.sample

import android.os.Looper
import android.util.Log
import com.quonfig.android.Quonfig
import com.quonfig.android.QuonfigConfigSource
import com.quonfig.android.QuonfigLogLevel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * The CI check of the minified (R8) sample on the emulator: launched with
 * `--ez selfCheck true`, it drives the public API in fixture mode and logs one
 * `SELF-CHECK PASS` or `SELF-CHECK FAIL: <reason>` line under the
 * [SampleApp.TAG] tag. `sample/scripts/minified-smoke.sh` waits for it.
 */
internal object SelfCheck {
    const val EXTRA = "selfCheck"

    suspend fun run(app: SampleApp) {
        if (!app.fixtureMode) {
            Log.i(SampleApp.TAG, "SELF-CHECK SKIPPED: a live SDK key is configured")
            return
        }
        try {
            val q = withTimeout(30_000) { app.client.filterNotNull().first() }
            withTimeout(30_000) { q.waitForReady() }
            // A re-run on an install with a cache returns at once on CACHE (CONTINUE);
            // wait for the background confirm fetch to land the network copy.
            withTimeoutOrNull(30_000) {
                while (q.source != QuonfigConfigSource.NETWORK) delay(100)
            }
            check(q.source == QuonfigConfigSource.NETWORK) { "source=${q.source}, expected NETWORK" }

            expectUser(q, SampleUser.ALICE, newCheckout = true, color = "green", debugPasses = true)

            val before = q.changes.value
            val notified = AtomicInteger(0)
            val offMain = AtomicInteger(0)
            q
                .subscribe {
                    if (Looper.myLooper() != Looper.getMainLooper()) offMain.incrementAndGet()
                    notified.incrementAndGet()
                }.use {
                    withTimeout(30_000) { app.switchUser(SampleUser.BOB) }
                    expectUser(q, SampleUser.BOB, newCheckout = false, color = "purple", debugPasses = false)
                    check(q.changes.value > before) { "changes did not advance after updateContext" }
                    // The listener is posted to the main thread; give the post a moment to run.
                    withTimeout(5_000) { while (notified.get() == 0) delay(50) }
                }

            check(offMain.get() == 0) { "listener called off the main thread" }

            @Suppress("UNCHECKED_CAST")
            val pricing = q.json(SampleFlags.PRICING) as? Map<String, Any?>
            check(pricing?.get("currency") == "USD") { "pricing json=$pricing" }
            check(q.int(SampleFlags.RATE_LIMIT, 0) > 250) { "rate-limit=${q.int(SampleFlags.RATE_LIMIT, 0)}" }

            q.flush()
            Log.i(SampleApp.TAG, "SELF-CHECK PASS (listener calls, all on the main thread: ${notified.get()})")
        } catch (e: Throwable) {
            Log.e(SampleApp.TAG, "SELF-CHECK FAIL: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun expectUser(
        q: Quonfig,
        user: SampleUser,
        newCheckout: Boolean,
        color: String,
        debugPasses: Boolean,
    ) {
        val name = user.key
        check(q.isEnabled(SampleFlags.NEW_CHECKOUT) == newCheckout) { "$name: new-checkout" }
        check(q.string(SampleFlags.BUTTON_COLOR, "blue") == color) { "$name: button-color=${q.string(SampleFlags.BUTTON_COLOR, "blue")}" }
        check(q.shouldLog(QuonfigLogLevel.DEBUG, SampleFlags.LOG_LEVEL) == debugPasses) { "$name: DEBUG gate" }
        check(q.shouldLog(QuonfigLogLevel.WARN, SampleFlags.LOG_LEVEL)) { "$name: WARN gate" }
    }
}
