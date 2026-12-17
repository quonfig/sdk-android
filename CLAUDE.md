# sdk-android

Quonfig Android SDK, written in Kotlin (`com.quonfig:sdk-android`, package `com.quonfig.android`).
Mirrors `sdk-swift` in API shape and behaviour. Plan: `../project/plans/2026-12-15-sdk-kotlin.md`. Renamed from sdk-kotlin on 2026-12-17; the telemetry client name is "android".

- Android-only library, minSdk 24, Kotlin 1.9+ consumer floor, jvmTarget 11.
- Runtime deps: kotlinx-coroutines-android, androidx.lifecycle:lifecycle-process only. HTTP via HttpURLConnection, JSON via org.json. Any new runtime dep needs Jeff's OK.
- Public API changes go through the binary-compatibility-validator dump (`./gradlew apiDump`).
- Tests: `./gradlew :quonfig:testDebugUnitTest` (JVM), `./gradlew :quonfig:connectedDebugAndroidTest` (emulator, Test Orchestrator), `-PfixtureRun=1 --tests 'com.quonfig.android.fixture.*'` (real api-delivery in fixture mode, sibling checkout).
- CI jobs `Emulator smoke (API 33)` and `Fixture api-delivery (JVM)` are not required checks until 10 consecutive green runs; keep their names.
- `sample/` is the Compose sample app (not published; Compose deps are allowed there only). `:sample:testDebugUnitTest` covers its fixture server; `./gradlew :sample:assembleRelease && sample/scripts/minified-smoke.sh` runs the R8 build's self-check on a booted emulator.
- PRs only (main-ssdlc ruleset). Never publish to Maven Central without Jeff.
