package com.quonfig.sample

import android.app.Application
import android.util.Log
import com.quonfig.android.OnInitFailure
import com.quonfig.android.Quonfig
import com.quonfig.android.QuonfigInitException
import com.quonfig.android.QuonfigLogger
import com.quonfig.android.QuonfigOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Holds the Quonfig client for the whole app (the SDK is instance-only, D16).
 *
 * [onCreate] never blocks: it launches the init and returns at once. The UI
 * observes [client], which is null until the init returns.
 */
class SampleApp : Application() {
    /** App-wide scope: lives as long as the process. */
    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val clientState = MutableStateFlow<Quonfig?>(null)
    private val userState = MutableStateFlow(SampleUser.ALICE)
    private val initErrorState = MutableStateFlow<String?>(null)

    internal val client: StateFlow<Quonfig?> = clientState.asStateFlow()
    internal val user: StateFlow<SampleUser> = userState.asStateFlow()
    internal val initError: StateFlow<String?> = initErrorState.asStateFlow()

    /** Fixture mode: no `quonfig.sdkKey` in local.properties. */
    internal val fixtureMode: Boolean = BuildConfig.QUONFIG_SDK_KEY.isBlank()

    // Written on Dispatchers.IO during init, read by the UI.
    @Volatile
    internal var fixtureServer: FixtureServer? = null
        private set

    override fun onCreate() {
        super.onCreate()
        appScope.launch {
            try {
                val options = withContext(Dispatchers.IO) { buildOptions() }
                // CONTINUE: with no network and no cache the app starts on code
                // defaults and heals when a fetch lands. A cached copy for this
                // context is served at once.
                clientState.value =
                    Quonfig.initialize(
                        this@SampleApp,
                        quonfigContext = userState.value.context,
                        options = options,
                        onInitFailure = OnInitFailure.CONTINUE,
                    )
            } catch (e: QuonfigInitException) {
                // Only MissingSdkKey can reach here under CONTINUE.
                Log.e(TAG, "Quonfig init failed: ${e.javaClass.simpleName}")
                initErrorState.value = e.javaClass.simpleName
            }
        }
    }

    /** Switch user; returns once the new user's values are applied or the fetch failed. */
    internal suspend fun switchUser(next: SampleUser) {
        val q = clientState.value ?: return
        userState.value = next
        q.updateContext(next.context)
    }

    internal fun logger(q: Quonfig): QuonfigLogger = QuonfigLogger(q, SampleFlags.LOG_LEVEL)

    /** Runs on Dispatchers.IO: binding the fixture socket is I/O. */
    private fun buildOptions(): QuonfigOptions {
        if (!fixtureMode) {
            return QuonfigOptions
                .Builder(BuildConfig.QUONFIG_SDK_KEY)
                .apply { if (BuildConfig.QUONFIG_DOMAIN.isNotBlank()) domain(BuildConfig.QUONFIG_DOMAIN) }
                .build()
        }
        val server = FixtureServer().also { fixtureServer = it }
        val base = "http://127.0.0.1:${server.start()}"
        return QuonfigOptions
            .Builder(FIXTURE_SDK_KEY)
            // Expected: the SDK logs one WARN that explicit apiURLs disable failover.
            .apiUrls(listOf(base))
            .telemetryUrl(base)
            // Short intervals so the demo shows poll-driven changes and telemetry quickly.
            .pollIntervalMillis(10_000)
            .telemetryFlushIntervalMillis(10_000)
            .build()
    }

    internal companion object {
        const val TAG = "QuonfigSample"

        /** Any non-blank value: the fixture server does not check it. */
        const val FIXTURE_SDK_KEY = "sample-fixture-mode"
    }
}
