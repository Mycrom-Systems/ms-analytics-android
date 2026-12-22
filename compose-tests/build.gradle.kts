// Runs ComposeOutline.kt, as it is published, on real Compose screens (Robolectric). The SDK is compiled against one old
// Compose version and must work with whatever version an app brings, so the workflow runs these with several.
plugins {
    id("com.android.library")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val compose = providers.gradleProperty("composeVersion").getOrElse("1.7.6")

android {
    namespace = "com.metricsensei.analytics.composetests"
    compileSdk = 35
    defaultConfig { minSdk = 24 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isIncludeAndroidResources = true }
}

// The newest Compose asks for a newer Android Gradle plugin than the SDK is built with; these tests run without it.
tasks.matching { it.name.endsWith("AarMetadata") }.configureEach { enabled = false }

// The tests look at the SDK's internal classes.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach { friendPaths.from(libraries) }

dependencies {
    testImplementation(project(":"))
    testImplementation("androidx.activity:activity-compose:1.8.2")
    testImplementation("androidx.compose.material:material:$compose")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
