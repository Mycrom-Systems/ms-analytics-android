# Metric Sensei Analytics for Android

Screens, events, sessions and revenue from an Android app into Metric Sensei Analytics. Kotlin, no dependencies
beyond the Android SDK. Android 6.0 (API 23)+.

## Install
Until it's published to Maven Central, add it as a Gradle module or with JitPack:
`implementation("com.github.Mycrom-Systems:ms-analytics-android:<tag>")` (JitPack builds it with `./gradlew publishToMavenLocal`).

## Use
1. In Metric Sensei, add the app under the client's Data sources > Websites & Apps (Android app, with its package
   name) and turn Analytics on for it. Note its site ID (`MS-XXXXXXXX`).
2. In the app (e.g. `Application.onCreate`):

```kotlin
import com.metricsensei.analytics.Analytics

Analytics.configure(this, siteId = "MS-XXXXXXXX")
Analytics.screen("Home")
Analytics.track("Purchase", mapOf("plan" to "pro"), revenue = 49.9, currency = "USD")
```

Property values can be text, numbers or true/false; anything else (and numbers JSON can't hold, like NaN) is left
out. `configure()` can be called again (another site ID or host); one send timer runs.

## Delivery
Events are sent every 10 seconds, at once when 20 are waiting, and when the app goes to the background (the SDK
watches the app's activities itself; `Analytics.flush()` sends right away if you want to). When the phone is offline
or the service is busy (HTTP 408, 429 or 5xx), the events stay queued and the SDK tries again after 10 seconds,
doubling up to 5 minutes. At most 1,000 events wait (the oldest go first), and an event more than 86,000 seconds
(about 24 hours) old is dropped when sent, because the service dates app events at most a day back. Waiting events
are also kept in `metricsensei_analytics_queue.json` in the app's private no-backup folder (`noBackupFilesDir`: never
in backups, removed with the app), written at most every 10 seconds and when the app goes to the background, so they
survive the app being closed. The file holds only what the SDK sends anyway, and is deleted once everything is sent.

Each event carries a random ID (`id`) and each batch one (`b`). A batch keeps its ID and its events on every retry,
also after a restart (a new batch's ID is written to the queue file before it is first sent, so even an app killed
mid-send resends it under the same ID), so when the service took a batch but its answer was lost, the retry is
recognised and counted once (the service answers "duplicate"). A 409 ("that batch is still being processed") and any
`Retry-After` the service sends make the SDK wait at least that long (at most an hour) before trying again.

Privacy: no advertising ID, Android ID or personal data is read. The visitor ID is random and kept in the app's
private preferences; `reset()` forgets it. The app needs the INTERNET permission (included in the library's manifest).

Opt-out: `Analytics.optOut()` drops every waiting event (and the queue file) and every unsent replay chunk, and
nothing is tracked, sent or recorded until `Analytics.optIn()`. The choice is kept between app runs. Opting out keeps
the visitor ID (`reset()` forgets it). `Analytics.visitorId()` returns the visitor ID (null before `configure()`), so
a person's access or erasure request can name it; it waits at most 2 seconds for the SDK's worker, so call it off the
main thread where you can.

## Session replay
Session replay records what a screen looked like as a wireframe: boxes with their positions, colours and
sizes, never pixels or screenshots. It is sent to `/v1/app/replay` and shown in Metric Sensei's session replay
player next to the session's screens and events.

It records only when all three hold:
1. **Consent.** The app called `Analytics.setReplayConsent(true)` in this run or an earlier one (kept between runs).
   Nothing is ever captured before that. `setReplayConsent(false)`, `optOut()` and `reset()` stop recording at once
   and drop every chunk not yet sent.
2. **The site's setting.** Session replay is switched on for the app's site (Data sources > Websites & Apps). The
   setting reaches the app in the answer to its normal event batches; a first launch records nothing until an answer
   says on. Only the setting is kept on the phone (private preferences), never recording data.
3. **Sampling.** The session is in the site's sample (e.g. 25% of sessions), worked out from the session ID the same
   way on every platform.

```kotlin
// After the person agreed (e.g. in your privacy or consent screen):
Analytics.setReplayConsent(true)
// Anything whose layout or taps could be personal: PIN pads, card and health details, choices that are personal:
Analytics.markPrivate(findViewById(R.id.pin_pad))
// A static label whose text may be shown in recordings (never personal data):
Analytics.unmask(findViewById(R.id.screen_title))
```

Masking (all on the device, before anything leaves the screen walk):
- All text is masked: a label is a box with no text. `Analytics.unmask(view)` (or the view tag string `"ms-unmask"`)
  shows the text of that view and the views inside it. The site's "mask all text" setting overrides any unmask,
  and after an app start no text is sent until the service has answered with the site's settings.
- `Analytics.markPrivate(view)` (or the view tag string `"ms-private"`) hides a view and everything in it: one grey
  box, nothing in it is read and no tap on it is recorded. It wins over any unmask.
- A number pad or keyboard the app draws itself from buttons or labels is found by its layout and shown as one grey
  box. Don't rely on that alone. Not found: keys in a ring (a dial), a turned pad, rows shifted sideways or a middle
  column set lower, fewer than seven keys on screen at once, keys taller than a fifth of the screen, keys that are
  images, digits with letters of the same size beside them, digits in only two columns that aren't all there, and a
  pad on a canvas that has other views in it. Mark every PIN pad private.
- The same rule makes many ordinary screens grey, in part or as a whole, and no tap on the grey is recorded: a feed with
  three buttons under each post, a list with three values in a row (name, quantity, price) from about four rows on, a
  product grid in three columns, wrapped tag chips, tables, calendars, and often a settings list with a label and a
  value in each row. That is the safe side, but heatmaps of such screens will be nearly empty.
- Text fields (`EditText`) are empty boxes and password fields "secure" boxes; they can never be unmasked.
- Images are placeholder boxes. WebView, maps, video, camera previews, SurfaceView/TextureView and the on-screen
  keyboard are grey boxes. Dialogs and other windows in front of the activity are not recorded (that second is
  skipped).
- Jetpack Compose: a Compose area is one grey box, unless the site turned on "Show SwiftUI and Compose screens" for
  the app; then it is an outline (next section). Views around it are recorded as usual.
- Taps are recorded as positions only (when a finger goes down on the app's own window). A tap on anything grey (a
  keypad, a private area, a web view, a map, Compose) is dropped. The screen is read at the touch itself, so this also
  holds for the first tap on a PIN pad that has just opened. Taps on a transparent keypad, and on a big custom view that
  draws itself (its class is the app's own and it has no views in it), are dropped as well. So are taps on a password
  field, and all taps until the service has answered in this app run.
- A screen with 400 boxes or more, or with too many labels to look through for keypads (about 200 of different widths
  can be enough), is one grey box and keeps no tap.

### Outlines of Compose screens
With "Show SwiftUI and Compose screens" on (off by default), a Compose area is recorded as bars where its texts are, and
boxes for its buttons, pictures and fields. What leaves the phone:
- A text is a bar, never its characters. The left and right of bars, boxes and pictures are rounded outwards, so a width
  doesn't give the words away. `Modifier.msUnmask()` on a `Text` shows the
  words of that one text, at their exact width. Use it only for fixed words such as a heading, never for a name, a message or account details. The
  site's "hide all text" setting overrides it.
- A field someone types in is one empty box as wide as the Compose area, the same empty or full. In it the
  SDK looks only for what you marked private. What stands beside or under a field that grows still moves with it, and
  hints at how much was typed: mark such a
  field and what is around it private.
- `Modifier.msPrivate()` hides a composable and everything in it, Android Views (`AndroidView`) included: one grey box,
  no tap recorded. Of an Android View that touches it, or that lies where a private list goes on out of sight, nothing is
  shown either. So a View just below a private list can disappear when the list gets long.
- Content descriptions, states (checked, selected, progress) and test tags are never read. A composable that clears its
  semantics is a grey box. Compose doesn't tell its colours, but Android Views in it show their background colour.
- A tap on an Android View inside Compose, or on something Compose has only a description or a test tag of, is dropped.
- A tap is kept only on a text, button, row or picture up to 72 points high, not over a picture that is higher. Anything
  higher could be a drawn keypad. A pad drawn row by row isn't noticed when each row can be tapped: it looks like a list,
  and taps on it are recorded. Mark it private.

An outline still shows how a screen is laid out, how many rows a list has and where someone tapped. So mark these
private: PIN pads and code entry, always, card and health details, and screens where the choice itself is personal. The
PIN pads listed above as not found (keys in a ring, shifted rows, fewer than seven keys on screen) were safe while
Compose was one grey box; in an outline taps on their keys are recorded unless you mark them. So are taps on a pad drawn
on a `Canvas` over words or buttons, when Compose has nothing to tell about it. Name screens yourself with fixed words: never put a name, message or account detail in a
screen name.

```kotlin
Text("Your basket", Modifier.msUnmask())
PinPad(Modifier.msPrivate())
```

A tap in an outlined area that meets nothing the outline shows is dropped. An area that takes too long to read (8 ms for all of a screen),
has too much in it, or uses a Compose version the SDK can't read stays one grey box. Tested with Compose 1.5.4, 1.7.6
and 1.13.1. The SDK doesn't bring Compose into your app.

Cadence and limits: at most one frame a second, only when the screen changed; a chunk is sent every 10 seconds or at
30 frames, and when the app goes to the background. At most 3 unsent chunks wait in memory (the oldest go first),
a chunk is at most 256 KB, and a session's recording stops after 300 chunks (about 50 minutes). Recording data is
never written to disk: an app killed with chunks waiting loses them. When the service answers that a session should
not be recorded (410) the SDK stops for that session; when the route is off (404) it stops for the app run;
a refused chunk (400, 413) is dropped; offline or busy (408, 429, 5xx) is tried once more after 10 seconds (or the
service's Retry-After, at most an hour), then dropped.

Google Play data safety form, when replay is on for the app: declare **App activity > App interactions** (taps and
screens viewed) and, if you unmask any text, **App activity > Other user-generated content** only if that text can
hold what people wrote. Data is collected (sent off the device), not shared with third parties, encrypted in transit
(HTTPS), used for **Analytics**, and the person can ask for it to be deleted (name the `visitorId()`). Collection is
optional for the person when you ask for consent before calling `setReplayConsent(true)`. Events alone (without
replay) are App activity > App interactions as before.

If the SDK itself fails (the service refuses a batch), it sends Metric Sensei a short report to `/v1/errors` so we
can fix it: at most 3 an app run, with the SDK version, the step, the error and the OS version. Never the visitor
ID, events or anything about the person; being offline is never reported.

MIT license.

## Build
JDK 17 and the Android SDK (platform 35): `./gradlew assembleRelease lint test`. The logic is in `Tracker.kt` and
`Replay.kt` (plain Kotlin, no Android classes), so the unit tests in `src/test` run on the JVM. `ReplayCapture.kt`
(the screen walk and the tap observer) and `Analytics.kt` are the Android parts. `src/test/resources/hash_vectors.json`
and `tap_vectors.json` are copies of the files in ms-analytics' `tests/data/app_sdk/` (the shared sampling vectors, and
which taps may be kept): copy them again when they change.

## Releasing
The version is written in four places that must agree: `version` in `build.gradle.kts`, both `put("sv", ...)` calls
in `Tracker.kt` and the replay body's `put("sv", ...)` in `Replay.kt` (ms-core `scripts/check-packages.py` reads
every one in `src/main` and fails when they differ). Raise it with any
change. After the next prod release, ms-core `scripts/publish-packages.py` tags `v<version>` and JitPack builds
that tag. Every field the SDK sends must be one ms-analytics' `/v1/app`, `/v1/app/replay` or `/v1/errors` reads
(ms-analytics `tests/test_app_sdk_contract.py` reads this repo's source and treats every `put("name"` in `src/main`
as a sent field): build anything kept on the phone with `mapOf(...)` or mark its line `// not sent`. The wire
contract for all four mobile SDKs is the project's `mobile-sdks/contract.md`.
