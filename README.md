# Quonfig Android SDK

Android client SDK, written in Kotlin, for [Quonfig](https://quonfig.com) feature flags and
dynamic config.

- Artifact: `com.quonfig:sdk-android` (AAR), package `com.quonfig.android`
- Android 7.0+ (minSdk 24), Kotlin and Java
- Runtime dependencies: `kotlinx-coroutines-android` and
  `androidx.lifecycle:lifecycle-process`. Nothing else.

This is a **client** SDK, the Android counterpart of the Swift SDK. It sends a
context to Quonfig, gets back the values Quonfig evaluated for it, caches them,
polls for updates and reports evaluation counts. It does not evaluate targeting
rules on the device. Use a **client (frontend) SDK key** (`qf_pk_...`): an APK
can be unpacked, so never ship a backend key in one.

## Install

The first release (`0.1.0`) is not published yet. Once it is, add it from
Maven Central:

```kotlin
// build.gradle.kts
dependencies {
    implementation("com.quonfig:sdk-android:0.1.0")
}
```

The SDK declares the `INTERNET` permission in its manifest.

### Requirements (consumer floor)

| | Minimum |
|---|---|
| Android | API 24 (Android 7.0) |
| Kotlin compiler | 1.9 (the SDK's metadata is readable by Kotlin 1.9; it is built with `apiVersion`/`languageVersion` 1.9) |
| kotlinx-coroutines | 1.8 (the SDK depends on 1.8.1, built against Kotlin 1.9) |
| Bytecode | Java 11 (`jvmTarget = 11`) |
| Android Gradle Plugin | 8.x (needed for a library compiled against SDK 35) |
| compileSdk of your app | 35 |

Java-only apps can use the SDK too: every suspend function has a callback twin.

## Quick start (Kotlin)

```kotlin
import com.quonfig.android.OnInitFailure
import com.quonfig.android.Quonfig
import com.quonfig.android.QuonfigContext
import kotlin.time.Duration.Companion.seconds

val context =
    QuonfigContext.Builder()
        .context("user") {
            put("key", "u_123")
            put("email", "ada@example.com")
            put("plan", "pro")
        }
        .build()

val quonfig = Quonfig.initialize(
    context = applicationContext,
    sdkKey = "qf_pk_...",
    quonfigContext = context,
    onInitFailure = OnInitFailure.CONTINUE, // see "Init failure modes"
)

// Synchronous reads from memory: never block, never throw.
val on = quonfig.isEnabled("new-checkout")
val color = quonfig.string("button-color", "blue")
val limit = quonfig.int("rate-limit", 100L)            // Long
val ratio = quonfig.double("sample-rate", 0.1)
val hosts = quonfig.stringList("allowed-hosts", emptyList())
val wait = quonfig.duration("request-timeout", 30.seconds) // kotlin.time.Duration
val pricing = quonfig.json("pricing")                  // Map / List / scalar, or null
val details = quonfig.details("new-checkout")          // value, reason, variant, ...
```

`initialize` is a suspend function. Call it from a coroutine, never with
`runBlocking` on the main thread (see the next section).

For more options use `QuonfigOptions.Builder`:

```kotlin
val options = QuonfigOptions.Builder("qf_pk_...")
    .domain("quonfig.com")             // default; primary.<domain> and secondary.<domain>
    .pollIntervalMillis(60_000)        // default 60s; 0 or less turns polling off
    .collectEvaluationSummaries(true)  // default true
    .build()

val quonfig = Quonfig.initialize(applicationContext, quonfigContext = context, options = options)
```

## Quick start (Java)

```java
QuonfigOptions options = new QuonfigOptions.Builder("qf_pk_...").build();
QuonfigContext context = new QuonfigContext.Builder()
    .put("user", "key", "u_123")
    .put("user", "plan", "pro")
    .build();

Quonfig.initializeAsync(getApplicationContext(), options, context, (quonfig, error) -> {
    // Runs on the main thread.
    if (error != null) {
        // QuonfigInitException.Timeout, Unavailable, Unauthorized or MissingSdkKey
        return;
    }
    boolean on = quonfig.isEnabled("new-checkout");
    long limit = quonfig.getInt("rate-limit", 100L);    // int/double are getInt/getDouble in Java
    double ratio = quonfig.getDouble("sample-rate", 0.1);
    long timeoutMs = quonfig.durationMillis("request-timeout", 30_000L);
}, OnInitFailure.CONTINUE);
```

The other Java twins: `waitForReadyAsync`, `updateContextAsync`, `flushAsync`
and `shutdownAsync`. Callbacks are `fun interface`s, so Java lambdas fit, and
they run on the main thread. `initializeAsync`, `waitForReadyAsync` and
`updateContextAsync` return a `QuonfigCancellable`; `flushAsync` and
`shutdownAsync` return nothing.

## Initialize in `Application.onCreate` without blocking

Start the init from your `Application` and return at once. Keep the client in
the `Application` (or your DI container): the SDK has no global singleton.

```kotlin
class MyApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _quonfig = MutableStateFlow<Quonfig?>(null)
    val quonfig: StateFlow<Quonfig?> = _quonfig

    override fun onCreate() {
        super.onCreate()
        appScope.launch {
            try {
                _quonfig.value = Quonfig.initialize(
                    this@MyApp,
                    sdkKey = BuildConfig.QUONFIG_SDK_KEY,
                    quonfigContext = currentUserContext(),
                    onInitFailure = OnInitFailure.CONTINUE,
                )
            } catch (e: QuonfigInitException) {
                // A blank key throws MissingSdkKey even under CONTINUE.
                // Leave the client null: the app runs on code defaults.
                Log.w("MyApp", "Quonfig init failed", e)
            }
        }
    }
}
```

- `onCreate` does not wait for the network. Screens observe `quonfig` and show
  code defaults (or a loading state) until it is set.
- `initialize` does its disk and network work on `Dispatchers.IO` and never
  waits on the main thread, so a call from `Dispatchers.Main` is safe.
- Do **not** write `runBlocking { Quonfig.initialize(...) }` in `onCreate`: it
  blocks app start for up to `initTimeout` (5s by default) and risks an ANR.
- With `OnInitFailure.CONTINUE` (or a cached copy on disk), `initialize`
  returns a client unless the key is blank (`MissingSdkKey`). Under the default
  `FAIL` it can also throw on timeout or a rejected key, so always catch
  `QuonfigInitException` (see the next section).

## Init failure modes

`initialize` returns once a config is available: from the network or from the
on-disk cache of an earlier run (a cached copy counts as config). With
`CONTINUE`, a cached copy returns at once and one background fetch confirms it.
With `FAIL` or `WAIT`, a cached copy does not return early: `initialize` waits
for the network up to `initTimeout`, then returns on the cache. Each attempt
is a hedged fetch: the secondary API host is tried 2s after the primary (at
once if the primary fails fast), and the first answer wins. Attempts retry with
backoff until `initTimeout` (default 5s). When there is no answer and no cached
copy by then, `onInitFailure` decides:

| Mode | What happens |
|---|---|
| `FAIL` (default) | `initialize` throws `QuonfigInitException.Timeout` (the last attempt hung), `Unavailable` (it failed fast, for example refused or an HTTP error) or `Unauthorized` (every API host rejected the key). No client is returned, so nothing keeps running. |
| `CONTINUE` | Returns a client that serves your code defaults. `isReady` is false and `source` is `DEFAULTS` until a config lands; it keeps retrying in the background and heals on its own. |
| `WAIT` | Keeps waiting and retrying with no upper bound. |

`initialize` throws `QuonfigInitException.MissingSdkKey` at once, in every mode,
when the key is blank.

```kotlin
val quonfig = Quonfig.initialize(app, sdkKey = key, quonfigContext = ctx,
    onInitFailure = OnInitFailure.CONTINUE, initTimeout = 3.seconds)
if (quonfig.source == QuonfigConfigSource.DEFAULTS) { /* running on code defaults */ }
quonfig.waitForReady() // suspends until a config (network or cache) is applied
```

`source` is `NETWORK`, `CACHE` or `DEFAULTS`. Log lines start with `[quonfig]`,
name the API hosts and never the SDK key. They go to `android.util.Log` (tag
`Quonfig`) unless you pass your own `QuonfigLogSink` in
`QuonfigOptions.Builder.logSink(...)`.

A rejected key after start-up (401, 403, 404 or 410 from every host) logs one
ERROR and slows polling to one attempt every 150-300s until a fetch is
accepted again.

## Context and `key`

A `QuonfigContext` maps context types (`user`, `device`, `team`, ...) to flat
attributes: strings, 64-bit integers, doubles, booleans and string lists.

- Give each context type a `key` attribute (`user.key`, `device.key`).
  Targeting rules match a context by its key, and the server only records an
  example context that has one. Give anonymous users a stable key too (for
  example a random ID you store).
- The context is sent to Quonfig on every fetch (see "Privacy"). Only put in
  it what your rules need.

## Getters and the typed-getter contract

Getters are synchronous and read an in-memory snapshot. They never block and
never throw, so they are safe on the main thread and in Compose. Every Quonfig
SDK follows the same contract: a getter returns a value only when the stored
config has the getter's type.

| Getter (Kotlin / Java) | Reads | Otherwise |
|---|---|---|
| `isEnabled(key)` | a bool config holding `true` | `false` |
| `string(key, default)` | string and log_level configs | `default` |
| `int(key, default)` / `getInt` | int configs; double configs only when whole and within +/-(2^53 - 1) (`3.0` gives `3`) | `default` |
| `double(key, default)` / `getDouble` | double and int configs (`30` gives `30.0`) | `default` |
| `stringList(key, default)` | string_list configs | `default` |
| `duration(key, default)` / `durationMillis(key, defaultMillis)` | duration configs inside the ISO-8601 grammar (`PT1.5S`) | `default` |
| `json(key)` | json configs, as plain `Map` / `List` / scalars (never `org.json` types) | `null` |
| `details(key, asType)` | the same rules | `reason = ERROR`, `errorCode = TYPE_MISMATCH`, no value |

- No string coercion: a stored `"false"` is a string, never a bool, and `"3"`
  is never an int.
- Numbers never truncate: `int` on a stored `3.9`, `1e300` or NaN returns your
  default.
- A wrong-type read logs one WARN per key (the key and the types, never the
  value). `isEnabled` also logs once per key when the key is missing.
- A missing key, or a client with no config yet, returns your default.

`details(key)` returns the value, `reason` (`STATIC`, `TARGETING_MATCH`,
`SPLIT`, `DEFAULT`, `ERROR`), `variant`, `ruleIndex`, `weightedValueIndex`,
`configId`, `configType` and `errorCode`.

Every typed getter except `json` takes `logExposure = false` for reads that
should not count in telemetry (debug screens, pre-render probes). A `json(key)`
read always counts:

```kotlin
val on = quonfig.isEnabled("new-checkout", logExposure = false)
```

## Observing changes

Values change when a poll, a foreground refresh or `updateContext` applies a
new config. Two ways to hear about it, both change-only (a poll that returns
the same values does nothing):

```kotlin
// A StateFlow<Long> that goes up once per applied change.
quonfig.changes.collect { render() }

// A listener, called on the main thread. Close the subscription to stop.
val subscription = quonfig.subscribe { render() }
subscription.close()
```

### Compose

The SDK ships no Compose code. Read the getters keyed on `changes`:

```kotlin
@Composable
fun CheckoutButton(quonfig: Quonfig) {
    val version by quonfig.changes.collectAsState()
    val showNew = remember(version) { quonfig.isEnabled("new-checkout") }
    if (showNew) NewCheckout() else OldCheckout()
}
```

## Switching context (`updateContext`)

```kotlin
quonfig.updateContext(
    QuonfigContext.Builder().context("user") { put("key", "u_456") }.build(),
)
```

- The previous context's values stop being served at once. Until the new
  fetch lands you get the new context's cached values (if this device has seen
  it before) or your code defaults, never the previous user's values.
- `updateContext` returns once the new context's fetch has applied or failed.
  A failure keeps the cache or defaults and does not throw.
- A fetch for the old context that is still in flight is cancelled and never
  served or saved. If a later switch replaces this one, this call returns as
  soon as it is replaced.
- Calling it with the same context refetches.
- It throws `IllegalStateException` after `shutdown()`.

## Lifecycle: what runs in the background

- While the app is in the foreground the client refetches every 60 seconds
  (`pollInterval`), with `ETag` / `If-None-Match`, so an unchanged config is a
  cheap `304`.
- When the app goes to the background (the process lifecycle's ON_STOP,
  about 700ms after the last Activity stops) polling stops and pending
  evaluation counts are sent once. When it comes back it refetches at once and
  polling restarts.
- Nothing runs while the app is in the background: no WorkManager, no
  AlarmManager, no wake-ups. A process started in the background (a receiver,
  a WorkManager job, a push message) does not poll or send telemetry until an
  Activity starts.
- There is no refresh on connectivity changes; the foreground refresh and the
  poll cover it.
- The lifecycle comes from androidx.startup. If your manifest removes
  `androidx.lifecycle.ProcessLifecycleInitializer`, the SDK logs one warning
  and polls continuously.
- `shutdown()` stops polling, sends pending evaluation counts and releases the
  client. It is idempotent. Call it if you replace a client; an app that keeps
  one client for the life of the process does not need to.

## Offline cache and backup exclusion

- The last values for each context (up to 10 contexts, least recently written
  dropped first) are kept on disk, so a cold start serves them before the
  network answers, and a failed fetch keeps the last known-good values.
- They live under the app's `noBackupFilesDir`, which Auto Backup never
  includes, so a restored or new device never gets another device's per-user
  values. Files are written atomically, so a process killed mid-write leaves
  the previous copy readable. The SDK does not use SharedPreferences.
- The file names come from a SHA-256 of the SDK key, domain and context, so
  the SDK key is never stored in clear text.
- Offline with a context this device has never seen, there is nothing to
  serve: evaluation happens on the server, so you get your code defaults until
  a fetch succeeds.

## Multiple processes

Initialize Quonfig in one process. Apps that run code in a second process
(`android:process=":sync"`) can create a client there and it works, but it
polls continuously, because the process lifecycle only reflects the main
process; the SDK logs one INFO line when that happens. The two processes share
`noBackupFilesDir`: cache writes are atomic and each process names its own
telemetry queue files, so they never corrupt each other's state.

## Telemetry

The client sends one thing to api-telemetry: evaluation summaries, a count of
each flag or config value your app read (`POST https://telemetry.<domain>/api/v1/telemetry/`,
about once a minute, plus a send when the app goes to the background, at
`shutdown()` and on `flush()`). Reads made with `logExposure = false`,
`details()` and reads of keys that do not exist are not counted. Turn it off
with `QuonfigOptions.Builder(key).collectEvaluationSummaries(false)`.

The client never sends contexts to api-telemetry. The context explorer's
example contexts and context shapes are recorded by the config server from the
context in each fetch, according to `collectContextMode` (default
`PERIODIC_EXAMPLE`; `SHAPE_ONLY` records attribute names and types only,
`NONE` records nothing).

A batch that cannot be sent is kept on disk (at most 5 batches, 512KB, 5
minutes old) and sent on a later tick or the next app start. Network errors,
timeouts, 408, 429 and 5xx are retried no sooner than 30s later. A 401, 403 or
404 turns telemetry off for the rest of the process. Telemetry never blocks a
read, and a telemetry failure never affects flag evaluation.

## Logging gate (`QuonfigLogger`)

Drive a logger's minimum level from a Quonfig `log_level` config, so you can
change verbosity from the dashboard without a release:

```kotlin
val log = QuonfigLogger(quonfig, "log-level.my-app")
log.debug { "cache warm: $count entries" } // the lambda runs only when DEBUG passes
log.warn("retrying after $error")
```

The levels are `TRACE < DEBUG < INFO < WARN < ERROR < FATAL`. A record is
written when its level is at or above the configured threshold, checked on
every call, so a change applies to the next line. With no `log_level` config,
everything is logged. Records go to `android.util.Log` (tag `Quonfig`) unless
you pass a `QuonfigLogSink`. For your own logging framework, use the decision
alone:

```kotlin
if (quonfig.shouldLog(QuonfigLogLevel.DEBUG, "log-level.my-app")) { /* ... */ }
```

Evaluation happens on the server for the client's one context, so one
`log_level` config gives one threshold for the whole client.

## ProGuard / R8

No rules needed. The SDK uses no reflection, and `consumer-rules.pro` is empty.
CI builds the sample app with R8 full mode and runs it on an emulator to check
this.

## Privacy

What the SDK sends:

- To Quonfig delivery (`primary.<domain>`, `secondary.<domain>`, over HTTPS):
  the context you pass, base64url-encoded in the request path, with your SDK
  key and a User-Agent naming the SDK version and the Android version. The
  server may keep example contexts (see `collectContextMode`).
- To api-telemetry (`telemetry.<domain>`): evaluation counts per flag and
  value, a random ID generated per client, and the SDK name and version. No
  context, no device identifier.

What the SDK stores on the device, under `noBackupFilesDir`: the evaluated
values for up to 10 recent contexts, and up to 5 unsent telemetry batches.

What the SDK does not do: it reads no device identifiers (no Android ID, no
advertising ID), does no tracking across apps, uses no HTTP cache (the request
path carries the context), and never writes to backed-up storage.

## Google Play Data safety

The Data safety form asks what your app collects and shares, including through
SDKs. For Quonfig, what to declare depends on what you put in the context:

| Data type | Collected by the SDK? |
|---|---|
| User IDs, email address, name, other personal info | Only the attributes you put in the context. They are sent to Quonfig to evaluate flags, and the server may keep example contexts. |
| Device or other IDs | Only if you put one in the context (for example `device.key`). The SDK reads none itself. |
| App interactions / diagnostics | Evaluation counts (which flag values were read), not linked to a user. |
| Location, contacts, financial, health, files, messages | No. |

- Data is encrypted in transit (HTTPS) unless you point the SDK at a plain
  HTTP URL yourself.
- The data is used for app functionality (feature flags and configuration),
  not for advertising or tracking.
- `collectContextMode(CollectContextMode.NONE)` stops the server keeping
  example contexts; `collectEvaluationSummaries(false)` stops evaluation counts.

## Sample app

`sample/` is a single-Activity Compose app (not published). It shows
non-blocking init with `OnInitFailure.CONTINUE` and the disk cache, a flag list
that re-renders through `changes.collectAsState()`, a button that switches
between two users with `updateContext`, and the log-level gate.

By default it runs against a small HTTP server inside the app, so it needs no
key and no network. To run it against your workspace, put a client key in the
gitignored `local.properties`:

```properties
quonfig.sdkKey=qf_pk_...
# optional, defaults to quonfig.com
quonfig.domain=quonfig.com
```

```bash
./gradlew :sample:installDebug
```

Debug builds of the sample trust user-installed CAs, so a local api-delivery
behind Caddy's internal CA works once that root certificate is installed on
the device and the domain resolves from it.

## Building

JDK 17 and the Android SDK (platform 35) are required. Point `sdk.dir` in the
gitignored `local.properties` at your SDK, or set `ANDROID_HOME`.

```bash
./gradlew spotlessCheck apiCheck :quonfig:testDebugUnitTest :sample:testDebugUnitTest :quonfig:lintDebug assembleRelease
./gradlew apiDump   # after an intended public API change; commit quonfig/api/quonfig.api
```

Emulator smoke tests (`quonfig/src/androidTest`) need a running emulator or
device (CI uses an API 33 ATD image). They run under AndroidX Test
Orchestrator, one process per test, so the process-restart cache test is real.
The minified sample check installs the R8 release build and waits for its
self-check:

```bash
./gradlew :quonfig:connectedDebugAndroidTest
./gradlew :sample:assembleRelease && sample/scripts/minified-smoke.sh
```

The suite against a real api-delivery in fixture mode spawns api-delivery from
a sibling `../api-delivery` checkout (Go required) and the sibling
`../integration-test-data` fixtures; every other test run skips it:

```bash
./gradlew :quonfig:testDebugUnitTest --tests 'com.quonfig.android.fixture.*' -PfixtureRun=1
```

## License

MIT. See [LICENSE](LICENSE).
