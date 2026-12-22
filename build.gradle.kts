// Metric Sensei Analytics for Android (Kotlin, no dependencies beyond the Android SDK).
plugins {
    id("com.android.library") version "8.7.3"
    kotlin("android") version "2.1.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.0" apply false
    `maven-publish`
}

group = "com.metricsensei"
version = "1.6.0"

android {
    namespace = "com.metricsensei.analytics"
    compileSdk = 35
    defaultConfig {
        minSdk = 23
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isIncludeAndroidResources = true }
    publishing { singleVariant("release") { withSourcesJar() } }
}

// Unit tests run on the JVM (./gradlew test). The Android SDK's org.json is only a stub there, so the tests get the
// real one; neither is part of what apps install.
dependencies {
    // For ComposeOutline.kt only: apps bring their own Compose, or none. The oldest version it is checked against.
    compileOnly("androidx.compose.ui:ui:1.5.4")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // Real Android Views on the JVM, for the screen walk's tests.
    testImplementation("org.robolectric:robolectric:4.14.1")
}

// For JitPack (and a later Maven Central release): com.metricsensei:analytics:<version>.
publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "com.metricsensei"
            artifactId = "analytics"
            afterEvaluate { from(components["release"]) }
        }
    }
}
