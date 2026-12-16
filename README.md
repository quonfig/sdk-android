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
