# sdk-kotlin

Quonfig Kotlin/Android client SDK (`com.quonfig:sdk-android`, package `com.quonfig.sdk`).
Mirrors `sdk-swift` in API shape and behaviour. Plan: `../project/plans/2026-12-15-sdk-kotlin.md`.

- Android-only library, minSdk 24, Kotlin 1.9+ consumer floor, jvmTarget 11.
- Runtime deps: kotlinx-coroutines-android, androidx.lifecycle:lifecycle-process only. HTTP via HttpURLConnection, JSON via org.json. Any new runtime dep needs Jeff's OK.
- Public API changes go through the binary-compatibility-validator dump (`./gradlew apiDump`).
- Tests: `./gradlew :quonfig:testDebugUnitTest` (JVM), `./gradlew connectedDebugAndroidTest` (emulator).
- PRs only (main-ssdlc ruleset). Never publish to Maven Central without Jeff.
