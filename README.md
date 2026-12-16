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
