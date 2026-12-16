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
    namespace = "com.quonfig.sdk"
    compileSdk = 35

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    testOptions {
        unitTests.all {
            // Tests assert the SDK reports the build's version without copying the literal.
            it.systemProperty("quonfig.expectedSdkVersion", project.version.toString())
            // The ITD checkout the drift-guard tests read. CI checks it out beside
            // sdk-kotlin (pinned tag); -PitdDir=<path> points at another checkout.
            val itdDir =
                providers.gradleProperty("itdDir").orNull
                    ?: rootProject.layout.projectDirectory
                        .dir("../integration-test-data")
                        .asFile.absolutePath
            it.systemProperty("quonfig.itdDir", itdDir)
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
}

mavenPublishing {
    publishToMavenCentral(SonatypeHost.CENTRAL_PORTAL, automaticRelease = true)
    signAllPublications()
    configure(AndroidSingleVariantLibrary(variant = "release", sourcesJar = true, publishJavadocJar = true))
}
