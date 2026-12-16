import com.diffplug.gradle.spotless.SpotlessExtension

plugins {
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.dokka) apply false
    alias(libs.plugins.vanniktech.publish) apply false
    alias(libs.plugins.spotless)
    alias(libs.plugins.bcv)
}

// Public API dump lives in quonfig/api/quonfig.api. A PR that changes the public
// surface shows the diff there (constitution: SDK-facing API surface).
apiValidation {
    // nonPublicMarkers / ignoredPackages added here as internal packages appear.
}

extensions.configure<SpotlessExtension> {
    kotlin {
        target("quonfig/src/**/*.kt")
        ktlint(libs.versions.ktlint.get())
        trimTrailingWhitespace()
        endWithNewline()
    }
    kotlinGradle {
        target("*.gradle.kts", "quonfig/*.gradle.kts")
        ktlint(libs.versions.ktlint.get())
    }
}
