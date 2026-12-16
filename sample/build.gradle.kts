import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

// The sample app (plan section 13): a single-Activity Compose app, never published.
// Compose and activity-compose are sample-only dependencies; the library ships none.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// The SDK key comes from the gitignored local.properties (`quonfig.sdkKey=qf_pk_...`).
// Without one the app runs against its in-process fixture server.
val localProperties =
    Properties().apply {
        val file = rootProject.file("local.properties")
        if (file.isFile) file.inputStream().use { load(it) }
    }

fun localProperty(name: String): String = localProperties.getProperty(name).orEmpty().trim()

fun buildConfigString(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "com.quonfig.sample"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.quonfig.sample"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "QUONFIG_SDK_KEY", buildConfigString(localProperty("quonfig.sdkKey")))
        buildConfigField("String", "QUONFIG_DOMAIN", buildConfigString(localProperty("quonfig.domain")))
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    buildTypes {
        release {
            // R8 full mode (the AGP 8 default). CI builds this and runs it on the
            // emulator, which checks the SDK needs no consumer keep rules (plan section 11).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Not published: the debug key lets CI install the minified build.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {
    implementation(project(":quonfig"))
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)

    testImplementation(libs.junit)
    // android.jar stubs org.json in JVM tests.
    testImplementation(libs.org.json)
}
