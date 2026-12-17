import com.vanniktech.maven.publish.AndroidSingleVariantLibrary
import com.vanniktech.maven.publish.SonatypeHost
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.dokka)
    alias(libs.plugins.vanniktech.publish)
}

group = providers.gradleProperty("GROUP").get()
version = providers.gradleProperty("VERSION_NAME").get()

android {
    namespace = "com.quonfig.android"
    compileSdk = 35

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Test Orchestrator runs each test in its own process. Package data is kept
        // between tests, so ProcessRestartCacheTest reads in a fresh process the
        // cache its previous test wrote (plan section 11).
        testInstrumentationRunnerArguments["clearPackageData"] = "false"
        // staging-smoke.yaml only: the staging frontend key for StagingProbeTest, which
        // skips without it. Passed to `am instrument` at run time, not built into an APK.
        providers
            .environmentVariable("QUONFIG_STAGING_FRONTEND_SDK_KEY")
            .orNull
            ?.takeIf { it.isNotBlank() }
            ?.let { testInstrumentationRunnerArguments["quonfigStagingSdkKey"] = it }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    testOptions {
        // The test APK targets a current SDK, so API 28+ network rules (no cleartext
        // by default) apply to the emulator smoke test as they do in customer apps.
        targetSdk = 35
        execution = "ANDROIDX_TEST_ORCHESTRATOR"
        animationsDisabled = true
        unitTests.all {
            // Tests assert the SDK reports the build's version without copying the literal.
            it.systemProperty("quonfig.expectedSdkVersion", project.version.toString())
            // The ITD checkout the drift-guard tests read. CI checks it out beside
            // sdk-android (pinned tag); -PitdDir=<path> points at another checkout.
            val itdDir =
                providers.gradleProperty("itdDir").orNull
                    ?: rootProject.layout.projectDirectory
                        .dir("../integration-test-data")
                        .asFile.absolutePath
            it.systemProperty("quonfig.itdDir", itdDir)
            // FixtureApiDeliveryTest runs only with -PfixtureRun=1 (CI job "Fixture api-delivery (JVM)"):
            // it spawns real api-delivery processes in fixture mode from -PapiDeliveryDir
            // (default: a sibling checkout), using -PapiDeliveryBin when it is already built.
            providers.gradleProperty("fixtureRun").orNull?.let { run -> it.systemProperty("quonfig.fixtureRun", run) }
            val apiDeliveryDir =
                providers.gradleProperty("apiDeliveryDir").orNull
                    ?: rootProject.layout.projectDirectory
                        .dir("../api-delivery")
                        .asFile.absolutePath
            it.systemProperty("quonfig.apiDeliveryDir", apiDeliveryDir)
            providers.gradleProperty("apiDeliveryBin").orNull?.let { bin -> it.systemProperty("quonfig.apiDeliveryBin", bin) }
            it.systemProperty(
                "quonfig.fixtureLogDir",
                layout.buildDirectory
                    .dir("fixture-logs")
                    .get()
                    .asFile.absolutePath,
            )
        }
    }
}

kotlin {
    // JDK 17 builds; the shipped bytecode targets Java 11 (plan section 3, D14).
    jvmToolchain(17)
    explicitApi()
    // The POM must not pull a Kotlin 2.x stdlib into Kotlin 1.9 consumers (D14 A):
    // a 1.9 compiler cannot read 2.2 stdlib metadata.
    coreLibrariesVersion = "1.9.24"
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
        // Consumer floor: metadata readable by Kotlin 1.9 compilers (D14 A).
        apiVersion.set(KotlinVersion.KOTLIN_1_9)
        languageVersion.set(KotlinVersion.KOTLIN_1_9)
        // Kotlin 2.2 warns that 1.9 is deprecated; the floor is deliberate.
        freeCompilerArgs.add("-Xsuppress-version-warnings")
    }
}

dependencies {
    // The only runtime deps besides the stdlib (plan section 4).
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.lifecycle.process)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.org.json)
    testImplementation(libs.snakeyaml)

    // Emulator smoke test (src/androidTest, plan section 11). Test APK only; the AAR ships none of it.
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.mockwebserver)
    androidTestUtil(libs.androidx.test.orchestrator)
    androidTestUtil(libs.androidx.test.services)
}

mavenPublishing {
    publishToMavenCentral(SonatypeHost.CENTRAL_PORTAL, automaticRelease = true)
    signAllPublications()
    configure(AndroidSingleVariantLibrary(variant = "release", sourcesJar = true, publishJavadocJar = true))
}
