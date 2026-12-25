# Start here: ms-analytics-android

Read this first instead of exploring the code. It is short on purpose.

## What it is
Metric Sensei Analytics for Android (Kotlin library, JitPack). Sends app events to ms-analytics' `/v1/app` and `/v1/errors`,
and session replay wireframes to `/v1/app/replay`.

## Layout
- `src/main/kotlin/`: `Tracker.kt` (events logic, opt-out, reads `replay` from answers), `Replay.kt` (replay
  controller: consent, settings, sampling, chunks, upload; no Android imports), `ReplayPrivacy.kt` (keypad detection, which
  taps are kept), `ReplayCapture.kt` (View tree walk, tap observer), `Analytics.kt` (public API, threads, storage, network). `src/main/res/values/ids.xml`:
  `ms_unmask`, `ms_private`.
- `src/test/kotlin/`: `TrackerTest.kt`, `ReplayTest.kt` (ports the React Native SDK's replay tests);
  `src/test/resources/hash_vectors.json`, `tap_vectors.json` (copies of ms-analytics' shared vectors).

## Build and tests
- JDK 17 + Android SDK 35: `./gradlew assembleRelease lint test`.
- `ReplayCaptureTest.kt` runs on real Views with Robolectric, which downloads one Android image on its first run.
- In a cloud container: unzip Google's command line tools into `$ANDROID_HOME/cmdline-tools/latest`, then
  `sdkmanager "platforms;android-35" "build-tools;34.0.0"`, and the full `./gradlew build` (lint included) works. When
  Maven Central answers 429, put its mirror `https://maven-central.storage-download.googleapis.com/maven2` first with a
  Gradle init script, and for Robolectric add `-Drobolectric.dependency.repo.id=mirror` and
  `-Drobolectric.dependency.repo.url=<the mirror>` to `JAVA_TOOL_OPTIONS`.

## Release
- Raise the version in all four places (README "Releasing"); the platform's next prod release
  tags `v<version>` and JitPack builds it.

## Gotchas
- Every field sent must be one ms-analytics reads; change both together. Every `put("name"` in `src/main` counts as
  sent: build saved copies with `mapOf` or mark the line `// not sent`.
- Never write recording data (frames, taps, chunks) to disk; only replay settings and the consent/opt-out flags.
- Keep replay behaviour the same as the React Native (`src/replay.ts`) and Flutter (`replay_controller.dart`) SDKs.
- Taps (since 1.5.0) are judged against the screen read at the touch, before the app reacts; anything grey or unread
  drops the tap. `ReplayPrivacy.kt` must stay the same as the other three SDKs' copies (`tap_vectors.json`). The server
  drops all taps sent by versions before this.
- Views that must stay grey are known by class name; `consumer-rules.pro` keeps those names in apps that shrink their
  code (without it Compose's view is renamed and passes for an ordinary one). A name added to `GREY_NAMES` goes there too.
- Compose screens are one grey box, or outlines when `/v1/app` answers `replay.outlines` true (`ComposeOutline.kt`,
  frames marked `"ol": 1`). The SDK is compiled against an old Compose (`compileOnly`) and never brings it along. Its
  tests are in `compose-tests/` (never published): `./gradlew :compose-tests:testDebugUnitTest -PcomposeVersion=1.13.1`.
  Never read a text that isn't sent, a description, a state or a test tag there.

## Read next
- `README.md`: Use, Delivery, Releasing.
- Keep this note current: change it in the same commit when the layout, a test command or a gotcha changes.
