# Quonfig Android SDK (Kotlin)

Kotlin/Android client SDK for [Quonfig](https://quonfig.com) feature flags and dynamic config.
Artifact: `com.quonfig:sdk-android` (not yet published).

Work in progress. Design: `project/plans/2026-12-15-sdk-kotlin.md` in the Quonfig monorepo (epic `qfg-lt5cr`).

## Building

JDK 17 and the Android SDK (platform 35) are required. Point `sdk.dir` in the
gitignored `local.properties` at your SDK, or set `ANDROID_HOME`.

```bash
./gradlew spotlessCheck apiCheck :quonfig:testDebugUnitTest :quonfig:lintDebug assembleRelease
./gradlew apiDump   # after an intended public API change; commit quonfig/api/quonfig.api
```

Emulator smoke tests (`quonfig/src/androidTest`) need a running emulator or
device (CI uses an API 33 ATD image). They run under AndroidX Test
Orchestrator, one process per test, so the process-restart cache test is real:

```bash
./gradlew :quonfig:connectedDebugAndroidTest
```

The suite against a real api-delivery in fixture mode spawns api-delivery from
a sibling `../api-delivery` checkout (Go required) and the sibling
`../integration-test-data` fixtures; every other test run skips it:

```bash
./gradlew :quonfig:testDebugUnitTest --tests 'com.quonfig.sdk.fixture.*' -PfixtureRun=1
```

## Lifecycle, offline cache and processes

- While the app is in the foreground the client refetches every 60 seconds
  (`pollInterval`). When the app goes to the background (the process
  lifecycle's ON_STOP) polling stops and the pending evaluation summaries are
  sent once. When it comes back it refetches at once and polling restarts.
  Nothing runs in the background: a process started in the background (a
  receiver, WorkManager or a push message) does not poll or send telemetry
  until an Activity starts.
- The last values for each context (up to 10) are kept under the app's
  `noBackupFilesDir`, so a cold start serves them before the network answers.
  That directory is never included in Auto Backup, so a restored device does
  not get another device's per-user values.
- Initialize Quonfig in one process. In a secondary process (`:remote`,
  `:sync`) the client works but polls continuously, because the process
  lifecycle only reflects the main process.
- The lifecycle comes from androidx.startup. If your manifest removes
  `androidx.lifecycle.ProcessLifecycleInitializer`, the SDK logs one warning
  and polls continuously.

In Compose, read the getters keyed on `changes`:

```kotlin
val version by quonfig.changes.collectAsState()
val showBanner = remember(version) { quonfig.isEnabled("show-banner") }
```

## Telemetry

The client sends one thing to api-telemetry: evaluation summaries, a count of
each flag or config value your app read (`POST https://telemetry.<domain>/api/v1/telemetry/`,
about once a minute, plus a final send at `shutdown()` and on `flush()`).
Reads made with `logExposure = false`, `details()` and reads of keys that do
not exist are not counted. Turn it off with
`QuonfigOptions.Builder(key).collectEvaluationSummaries(false)`.

The client never sends contexts. The context explorer's example contexts and
context shapes are recorded by the config server from the context you pass,
according to `collectContextMode`. Give at least one named context a `key`
(for example `user.key`, including for anonymous users), or the server drops
the example.

A batch that cannot be sent is kept on disk (at most 5 batches, 512KB, 5
minutes old) and sent on a later tick or the next app start. A 401, 403 or 404
from api-telemetry turns telemetry off for the rest of the process; flag
evaluation is never affected.
