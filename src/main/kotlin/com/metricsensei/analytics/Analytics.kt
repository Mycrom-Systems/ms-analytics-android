// Metric Sensei Analytics for Android: screens, events, sessions and revenue, sent in batches to the client's
// Analytics. Add the app under Data sources > Websites & Apps (Android app, its package name), turn Analytics on
// for it, then (e.g. in Application.onCreate):
//
//     Analytics.configure(this, siteId = "MS-XXXXXXXX")
//     Analytics.screen("Home")
//     Analytics.track("Purchase", mapOf("plan" to "pro"), revenue = 49.9, currency = "USD")
//
// No advertising ID, Android ID or personal data is read. The visitor ID is random, kept in this app's private
// preferences; call reset() when someone signs out if their next session shouldn't join the last. optOut() stops
// everything (kept between runs) until optIn(); visitorId() gives the ID a privacy request can name.
//
// Session replay records a wireframe of the screen (boxes, never pixels; all text masked unless the app
// unmasks a view with unmask(view); typed text never) only when all of these hold: the app called
// setReplayConsent(true) in this run or an earlier one, the site's settings (sent back in each /v1/app answer) say
// on, and this session is in the site's sample. Recording data stays in memory and is never written to disk.
//
// Events are sent every 10 seconds, when 20 are waiting, and when the app goes to the background. When a send
// fails (offline, the service busy) they wait, at most 1,000 and for up to 86,000 seconds (about a day), and are
// tried again with a growing wait (10 seconds up to 5 minutes). Waiting events are also kept in a file in the app's
// private no-backup folder (never in backups, removed with the app), so they survive the app being closed.
//
// When the SDK itself fails (a batch the service refuses), it tells Metric Sensei so the problem can be fixed: at
// most 3 short reports an app run to /v1/errors, holding the SDK's version, the step, the error and the Android
// version. Never the visitor ID, events or anything about the person. Being offline isn't a failure and is never
// reported.
//
// The logic lives in Tracker.kt and Replay.kt (the screen walk in ReplayCapture.kt); this object only gives them a
// thread, timers, storage, the main thread and the network.
package com.metricsensei.analytics

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** The SDK's public API: see the file comment. Every call returns at once and never throws. */
object Analytics {
    /** Preference keys: the visitor ID and three small replay/opt-out values. Never recording data. */
    private const val KEY_VISITOR = "visitor"
    private const val KEY_REPLAY = "replay_settings"
    private const val KEY_CONSENT = "replay_consent"
    private const val KEY_OPT_OUT = "opt_out"
    /** The longest the worker waits for the main thread to read the screen before skipping that second. */
    private const val CAPTURE_WAIT_MS = 500L
    /** The longest visitorId() waits for the worker before answering from the preferences. */
    private const val VISITOR_WAIT_MS = 2000L

    /** Every call runs on this one thread, in order, so Tracker needs no locks and the app's thread never waits. */
    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "metricsensei-analytics").apply { isDaemon = true }
    }
    private var prefs: SharedPreferences? = null
    private var timer: ScheduledFuture<*>? = null
    /** The one-second replay timer; runs only while replay could record (saves battery otherwise). Worker only. */
    private var replayTimer: ScheduledFuture<*>? = null
    /** Mirrors replay.wanted for the main thread (the tap observer), set by [syncReplayTimer]. */
    @Volatile
    private var replayOn = false
    private val watchingLifecycle = AtomicBoolean(false)
    /** Consent and opt-out set before configure(), when the preferences can't be written yet. Worker only. */
    private var pendingConsent: Boolean? = null
    private var pendingOptOut: Boolean? = null
    /** The activity on screen (resumed), for replay capture. Only touched on the main thread. */
    private var current: WeakReference<Activity>? = null
    private val mainThread = Handler(Looper.getMainLooper())

    /** The visitor ID in the app's private preferences; not ready (null) until configure() has run. */
    private val visitors = object : VisitorStore {
        override fun get(): String? = prefs?.getString(KEY_VISITOR, null)
        override fun set(id: String) { prefs?.edit()?.putString(KEY_VISITOR, id)?.apply() }
        override fun clear() { prefs?.edit()?.remove(KEY_VISITOR)?.apply() }
    }

    /** The file holding waiting events; null until configure() has run. */
    private var queueFile: File? = null

    /** The waiting events in [queueFile], written to a temporary file first so a crash never leaves half a file. */
    private val saved = object : QueueStore {
        override fun load(): String? = queueFile?.takeIf { it.exists() }?.readText()
        override fun save(text: String?) {
            val file = queueFile ?: return
            if (text == null) {
                file.delete()
                return
            }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) tmp.delete()
        }
    }

    private val tracker: Tracker = Tracker(
        clock = System::currentTimeMillis,
        send = ::post,
        visitors = visitors,
        saved = saved,
        osVersion = Build.VERSION.RELEASE ?: "",
        language = { Locale.getDefault().toLanguageTag() },
        onReplaySettings = { raw ->
            replay.applySettings(raw)
            syncReplayTimer()
        },
    )

    /** The replay settings and consent in the app's private preferences (settings only, never recording data). */
    private val replayPrefs = object : ReplayPrefs {
        override fun saveSettings(text: String?) {
            val edit = prefs?.edit() ?: return
            if (text == null) edit.remove(KEY_REPLAY) else edit.putString(KEY_REPLAY, text)
            edit.apply()
        }

        override fun saveConsent(consent: Boolean) {
            val p = prefs
            if (p == null) pendingConsent = consent else p.edit().putBoolean(KEY_CONSENT, consent).apply()
        }
    }

    private val replay: ReplayController = ReplayController(
        clock = System::currentTimeMillis,
        capture = ::captureScreen,
        send = ::post,
        session = { tracker.sessionId to tracker.currentVisitorId() },
        prefs = replayPrefs,
        randomHex = { n -> UUID.randomUUID().toString().replace("-", "").take(n) },
    )

    /**
     * Start sending. [host] is for testing environments (e.g. https://analytics.api.dev.metricsensei.com).
     * Safe to call more than once: the latest site ID and host are used and one send timer runs.
     */
    fun configure(context: Context, siteId: String, host: String = "https://analytics.api.metricsensei.com") {
        val app = context.applicationContext
        run {
            val first = prefs == null
            val p = app.getSharedPreferences("metricsensei_analytics", Context.MODE_PRIVATE)
            prefs = p
            queueFile = File(app.noBackupFilesDir, "metricsensei_analytics_queue.json")
            tracker.configure(siteId, app.packageName, host)
            if (first) {
                // Choices made before configure() win over the saved ones, and are saved now.
                val optedOut = pendingOptOut ?: p.getBoolean(KEY_OPT_OUT, false)
                val consent = pendingConsent ?: p.getBoolean(KEY_CONSENT, false)
                pendingOptOut?.let { p.edit().putBoolean(KEY_OPT_OUT, it).apply() }
                pendingConsent?.let { p.edit().putBoolean(KEY_CONSENT, it).apply() }
                pendingOptOut = null
                pendingConsent = null
                tracker.setOptedOut(optedOut)
                val settings = ReplaySettings.fromSaved(p.getString(KEY_REPLAY, null))
                replay.configure(siteId, app.packageName, host, settings to consent)
                replay.setOptedOut(optedOut)
            } else {
                replay.configure(siteId, app.packageName, host)
            }
            // Called again (a new site ID, a test host): stop the earlier timer, or each call would add one.
            timer?.cancel(false)
            timer = worker.scheduleWithFixedDelay({ safely { tracker.flush() } }, 10, 10, TimeUnit.SECONDS)
            syncReplayTimer()
        }
        watchLifecycle(app)
    }

    /** A screen view (counted like a page view, path "/<name>"); also names the screen in session replay. */
    fun screen(name: String) = run {
        replay.setScreen(name)
        tracker.screen(name)
    }

    /** A named event, with optional properties (text, numbers, true/false) and revenue. */
    fun track(name: String, props: Map<String, Any> = emptyMap(), revenue: Double? = null, currency: String? = null) =
        run { tracker.track(name, props, revenue, currency) }

    /**
     * Forget the visitor ID and end the session (a new ID is made on the next event). Replay stops for the old
     * session and drops anything it hadn't sent.
     */
    fun reset() = run {
        tracker.reset()
        replay.reset()
    }

    /** Send what is queued now (events and replay). Also done by itself when the app goes to the background. */
    fun flush() = run {
        tracker.flush(force = true)
        replay.flush()
    }

    /**
     * The person's consent to session replay, kept between app runs. Nothing is recorded until this is called with
     * true (in this run or an earlier one). false stops recording at once and drops every unsent chunk.
     */
    fun setReplayConsent(consent: Boolean) = run {
        replay.setConsent(consent)
        syncReplayTimer()
    }

    /**
     * The person opted out: drop every waiting event (and the saved copy) and every unsent replay chunk, send
     * nothing and record nothing until [optIn]. Kept between app runs. The visitor ID is kept; [reset] forgets it.
     */
    fun optOut() = run { setOptedOut(true) }

    /** Undo [optOut]. Replay still needs consent ([setReplayConsent]) and the site's replay setting. */
    fun optIn() = run { setOptedOut(false) }

    /**
     * The random visitor ID this app sends (null before [configure]), so a privacy request (access or erasure) can
     * name it. Asks the SDK's worker thread, waiting at most 2 seconds; if the worker is busy (a slow network) the
     * saved ID is returned instead. Better called off the main thread.
     */
    fun visitorId(): String? = try {
        worker.submit(Callable { tracker.currentVisitorId() }).get(VISITOR_WAIT_MS, TimeUnit.MILLISECONDS)
    } catch (_: Throwable) {
        try {
            prefs?.getString(KEY_VISITOR, null)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Shows [view]'s text, and that of the views inside it, in session replay (all text is masked by default). Use
     * it only for static labels that never hold personal data. Text fields and password fields are never shown,
     * and the site's "mask all text" setting overrides this. A view tag string "ms-unmask" does the same.
     */
    fun unmask(view: View) {
        try {
            view.setTag(R.id.ms_unmask, true)
        } catch (_: Throwable) {
        }
    }

    /**
     * Hides [view] and everything in it in session replay: one grey box, nothing in it is read and no tap on it is
     * recorded. For PIN pads, card and health details, and screens where a choice itself is personal. It wins over
     * [unmask]. A view tag string "ms-private" does the same. Call it before the view is shown.
     */
    fun markPrivate(view: View) {
        try {
            view.setTag(R.id.ms_private, true)
        } catch (_: Throwable) {
        }
    }

    /** Applies the opt-out to events and replay and keeps it (before configure(), once configure() runs). */
    private fun setOptedOut(out: Boolean) {
        val p = prefs
        if (p == null) pendingOptOut = out else p.edit().putBoolean(KEY_OPT_OUT, out).apply()
        tracker.setOptedOut(out)
        replay.setOptedOut(out)
        syncReplayTimer()
    }

    /** Starts the one-second replay timer when replay could record, and stops it when it can't. Worker only. */
    private fun syncReplayTimer() {
        val wanted = replay.wanted
        replayOn = wanted
        if (wanted && replayTimer == null) {
            replayTimer = worker.scheduleWithFixedDelay(
                { safely { replay.tick() } }, ReplayController.CAPTURE_MS, ReplayController.CAPTURE_MS, TimeUnit.MILLISECONDS,
            )
        } else if (!wanted) {
            replayTimer?.cancel(false)
            replayTimer = null
        }
    }

    /**
     * Reads the screen for replay: runs [ReplayCapture.capture] on the main thread and waits for it at most half a
     * second (a busy main thread just skips that second). Also puts the tap observer on the activity's window.
     * Runs on the worker thread; null when no activity is on screen.
     */
    private fun captureScreen(settings: ReplaySettings): ReplaySnapshot? {
        val result = AtomicReference<ReplaySnapshot?>(null)
        val skipped = AtomicBoolean(false)
        val done = CountDownLatch(1)
        mainThread.post {
            try {
                if (!skipped.get()) {
                    current?.get()?.let { activity ->
                        observeTaps(activity)
                        result.set(ReplayCapture.capture(activity, settings.maskText, settings.outlines))
                    }
                }
            } catch (_: Throwable) {
            } finally {
                done.countDown()
            }
        }
        if (!done.await(CAPTURE_WAIT_MS, TimeUnit.MILLISECONDS)) {
            skipped.set(true)
            return null
        }
        return result.get()
    }

    /** Wraps [activity]'s window callback (once) to notice taps while replay records. Main thread only. */
    private fun observeTaps(activity: Activity) {
        val window = activity.window ?: return
        val cb = window.callback ?: return
        if (cb is ReplayTapObserver) return
        val density = activity.resources.displayMetrics.density
        window.callback = ReplayTapObserver(cb, density) { x, y ->
            val settings = replay.tapSettings
            if (replayOn && settings != null) {
                // Read now, before the app reacts to the finger: the last frame may be from before a PIN pad opened.
                val at = System.currentTimeMillis()
                val screen = ReplayCapture.capture(activity, maskText = true, outlines = settings.outlines)
                if (screen != null) run { replay.addTap(x, y, at, screen) }
            }
        }
    }

    /** Runs [block] on the worker thread. */
    private fun run(block: () -> Unit) {
        worker.execute { safely(block) }
    }

    /**
     * Runs [block], swallowing anything it throws: analytics must never crash the app, and an exception would
     * also stop the repeating send timer for good.
     */
    private fun safely(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
        }
    }

    /**
     * Flushes when the app's last visible activity stops (the app went to the background), using the Android
     * SDK's own activity callbacks, so no extra library is needed. Registered once, whatever configure() does.
     */
    private fun watchLifecycle(context: Context) {
        val app = context as? Application ?: return
        if (!watchingLifecycle.compareAndSet(false, true)) return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            // Only touched on the main thread, where Android calls these.
            private var started = 0

            override fun onActivityStarted(activity: Activity) {
                started += 1
                if (started == 1) run { replay.setActive(true) }
            }

            override fun onActivityStopped(activity: Activity) {
                started = (started - 1).coerceAtLeast(0)
                // A rotation stops and restarts the activity: that isn't the app leaving the screen.
                if (started == 0 && !activity.isChangingConfigurations) {
                    run { replay.setActive(false) }
                    flush()
                }
            }

            override fun onActivityResumed(activity: Activity) {
                current = WeakReference(activity)
            }

            override fun onActivityPaused(activity: Activity) {
                if (current?.get() === activity) current = null
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /**
     * POSTs [body] as JSON to [url] and returns the service's status, Retry-After (seconds, turned into
     * milliseconds) and, for a 2xx answer, its body (at most 64 KB; it may carry the replay settings), or null when
     * there was no answer (offline).
     */
    private fun post(url: String, body: JSONObject): Answer? = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val text = if (code in 200..299) readBody(conn) else null
            Answer(code, conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.times(1000), text)
        } finally {
            conn.disconnect()
        }
    } catch (_: Exception) {
        null
    }

    /** The answer's body as text, at most 64 KB; null when it can't be read (the status still counts). */
    private fun readBody(conn: HttpURLConnection): String? = try {
        conn.inputStream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (out.size() < 64 * 1024) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            if (out.size() >= 64 * 1024) null else out.toString("UTF-8")
        }
    } catch (_: Exception) {
        null
    }
}
