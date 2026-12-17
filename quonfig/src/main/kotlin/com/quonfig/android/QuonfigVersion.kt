package com.quonfig.android

/**
 * The version of the Quonfig Android SDK.
 *
 * Mirrors `quonfigVersion` in sdk-swift's `Version.swift`. It is sent in the
 * `User-Agent` and telemetry `clientVersion`, and must equal `VERSION_NAME`
 * in `gradle.properties` (a unit test checks this).
 */
public object QuonfigVersion {
    /**
     * The SDK version string, for example `0.1.0`.
     *
     * A `@JvmField val`, not a `const`, so callers read the version of the AAR
     * on their runtime classpath rather than an inlined compile-time copy.
     */
    @JvmField
    public val NAME: String = "0.1.0-SNAPSHOT"
}
