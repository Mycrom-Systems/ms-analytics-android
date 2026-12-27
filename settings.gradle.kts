pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "ms-analytics-android"

// Tests only, never published: ComposeOutline.kt on real Compose screens. `-PcomposeVersion=1.7.6` picks the version.
include(":compose-tests")
