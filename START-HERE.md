# Start here: ms-analytics-android

Read this first instead of exploring the code. It is short on purpose.

## What it is
Metric Sensei Analytics for Android (Kotlin library, JitPack). Sends app events to ms-analytics' `/v1/app` and `/v1/errors`.

## Layout
- `src/main/kotlin/` (`Tracker.kt` holds the logic), `build.gradle.kts`, `jitpack.yml`.

## Build and tests
- JDK 17 + Android SDK 35: `./gradlew assembleRelease lint test`.

## Release
- Raise the version in all three places (README "Releasing"); the platform's next prod release
  tags `v<version>` and JitPack builds it.

## Gotchas
- Every field sent must be one ms-analytics reads; change both together.

## Read next
- `README.md`: Use, Delivery, Releasing.
- Keep this note current: change it in the same commit when the layout, a test command or a gotcha changes.
