// Session replay's logic without Android in it: the site's replay settings, the app's consent and opt-out, the
// sampling rule, cutting frames into chunks, the in-memory buffer and uploading chunks to POST /v1/app/replay with
// every answer the contract lists. A port of the React Native SDK's replay.ts (and the same decisions as the Flutter
// SDK's replay_controller.dart), so all the SDKs record alike.
//
// ReplayCapture.kt (Android) only turns the screen into a list of nodes; this class decides whether a frame is
// wanted at all and what happens to it. `Analytics` runs every call of this class on its one worker thread, so
// nothing here is locked; unit tests drive it directly with a fake clock, a fake capture and a fake sender.
//
// Recording data (frames, taps, chunks) only ever lives in memory here and is never written to disk; only the site's
// replay settings and the consent flag are saved (through ReplayPrefs).
package com.metricsensei.analytics

import org.json.JSONArray
import org.json.JSONObject

/**
 * A stable number from 0 to 99 for [text], shared by the web tag, the server (ms-analytics replay.bucket) and every
 * SDK: h starts at 0 and, for each character, becomes (h * 31 + character code) kept to 32 bits (unsigned); the
 * result is h % 100.
 */
internal fun replayBucket(text: String): Int {
    var h = 0L
    for (c in text) h = (h * 31 + c.code) and 0xFFFFFFFFL
    return (h % 100).toInt()
}

/**
 * True when session [sid] is recorded on a site that records [sample] percent of sessions:
 * replayBucket("r" + sid) < sample. A sample outside 0-100 is clamped; one that isn't a number records nothing.
 */
internal fun replaySampled(sid: String, sample: Double): Boolean {
    if (!sample.isFinite()) return false
    return replayBucket("r$sid") < sample.coerceIn(0.0, 100.0)
}

/**
 * The site's replay settings, as the latest /v1/app answer gave them ("replay": {"on", "sample", "maskText"}).
 * [on]: the site records sessions; [sample]: the share of sessions recorded, 0-100; [maskText]: all text is masked,
 * even text the app unmasked; [outlines]: Jetpack Compose areas are shown as outlines instead of one grey box.
 */
internal data class ReplaySettings(
    val on: Boolean,
    val sample: Double,
    val maskText: Boolean,
    val outlines: Boolean = false,
) {
    companion object {
        /**
         * Reads the "replay" object of a /v1/app answer; null (replay off) when there is none. A sample outside
         * 0-100 is clamped and a missing one counts as 0; a missing maskText counts as true and missing
         * outlines as false. So a malformed answer never records more than the site asked for.
         */
        fun parse(raw: JSONObject?): ReplaySettings? {
            if (raw == null) return null
            val s = raw.opt("sample")
            val sample = if (s is Number && s.toDouble().isFinite()) s.toDouble().coerceIn(0.0, 100.0) else 0.0
            return ReplaySettings(raw.opt("on") == true, sample, raw.opt("maskText") != false, raw.opt("outlines") == true)
        }

        /** Reads settings saved by [toSaved]; null when there are none or they can't be read. */
        fun fromSaved(text: String?): ReplaySettings? = try {
            text?.let { parse(JSONObject(it)) }
        } catch (_: Exception) {
            null
        }
    }

    /** These settings as text for the app's private preferences (kept on the phone, never sent). */
    fun toSaved(): String =
        JSONObject(mapOf("on" to on, "sample" to sample, "maskText" to maskText, "outlines" to outlines)).toString()
}

/**
 * One wireframe node as the contract describes it: its kind ("box", "text", "image", "input", "secure" or
 * "grey"), its position and size in points (dp) on the screen, and the optional background colour [bg], text
 * colour [fg] ("#rrggbb" or "#rrggbbaa"), corner radius [r], font size [fs] and text [tx].
 */
internal data class ReplayNode(
    val k: String,
    val x: Double,
    val y: Double,
    val w: Double,
    val h: Double,
    val bg: String? = null,
    val fg: String? = null,
    val r: Double? = null,
    val fs: Double? = null,
    val tx: String? = null,
    /**
     * Left, top, width and height of the whole box, when only a part of it shows; never sent. A key that is partly
     * scrolled away has the size of the others here.
     */
    val uncut: List<Double>? = null,
)

/**
 * What one capture saw: the nodes (back to front) and the screen's width and height in points (dp). [whole] is false
 * when a limit cut it short: a keypad or a private area may be missing, so no tap may be judged by it. [outlines] are
 * the Compose areas shown as outlines; their nodes are in [nodes] too. [unseen] is what takes touches without being
 * seen (in a transparent view, or drawn in a way that can't be told): never sent.
 */
internal class ReplaySnapshot(
    val nodes: List<ReplayNode>,
    val width: Double,
    val height: Double,
    val whole: Boolean = true,
    val outlines: List<ReplayOutline> = emptyList(),
    val unseen: List<ReplayNode> = emptyList(),
)

/**
 * One area shown as an outline: the [area] itself (its background), the nodes found in it, and two lists that are never
 * sent. A tap there is judged by [judged], back to front: where things really are, and what is there without the outline
 * knowing what it is ([UNKNOWN]). [secret] is all of every private place, also what is scrolled out of view.
 */
internal class ReplayOutline(
    val area: ReplayNode, val nodes: List<ReplayNode>, val judged: List<ReplayNode> = nodes,
    val secret: List<ReplayNode> = emptyList(),
) {
    companion object {
        /** The kind of a thing in [judged] that Compose doesn't tell what it is. */
        const val UNKNOWN = "unknown"
    }
}

/** Keeps the two small replay values on disk (the app's private preferences). Never used for recording data. */
internal interface ReplayPrefs {
    /** Saves the latest settings ([ReplaySettings.toSaved]); null removes them (replay off / none known). */
    fun saveSettings(text: String?)

    /** Saves the app's consent flag. */
    fun saveConsent(consent: Boolean)
}

/**
 * Records and uploads session replay; see the file comment. [clock] is milliseconds since the epoch; [capture]
 * returns the current screen for the settings in force (already masked by the capture code) or null when there is
 * nothing to capture;
 * [send] POSTs a JSON body and returns the answer, or null when there was none; [session] gives the events' current
 * session ID ("" when there is none yet) and visitor ID (null before configure), so a recording and its events
 * share one session and visitor. [randomHex] makes this launch's "tab" ID.
 */
internal class ReplayController(
    private val clock: () -> Long,
    private val capture: (ReplaySettings) -> ReplaySnapshot?,
    private val send: (url: String, body: JSONObject) -> Answer?,
    private val session: () -> Pair<String, String?>,
    private val prefs: ReplayPrefs,
    randomHex: (Int) -> String,
) {
    companion object {
        /** The least time between two captures. */
        const val CAPTURE_MS = 1000L
        /** A chunk is closed and sent this long after its first frame... */
        const val CHUNK_MS = 10_000L
        /** ...or once it holds this many frames. */
        const val MAX_FRAMES = 30
        /** Unsent chunks kept in memory; the oldest is dropped beyond this. */
        const val MAX_UNSENT = 3
        /** Chunks per recording: seq runs 0..299, then the recording stops. */
        const val MAX_SEQ = 300
        /** The largest body /v1/app/replay takes, in bytes. */
        const val MAX_BODY = 256 * 1024
        /** Bytes kept free in a chunk for its other fields and taps. */
        const val HEADER_ROOM = 16 * 1024
        /** Taps kept per chunk (more taps in 10 seconds are dropped, keeping the body small). */
        const val MAX_TAPS = 200
        /** Nodes per frame and characters per text, as the contract allows. */
        const val MAX_NODES = 400
        const val MAX_TEXT = 200
        /** The wait before the one retry of a chunk that got no answer, 408, 429 or 5xx. */
        const val RETRY_MS = 10_000L
        /** The longest Retry-After honoured. */
        const val MAX_RETRY_AFTER_MS = 60 * 60 * 1000L
        /** The longest screen name sent. */
        const val MAX_SCREEN = 100

        /** The kinds a node may have; anything else is dropped. */
        private val KINDS = setOf("box", "text", "image", "input", "secure", "grey")
        /** A colour the contract allows: "#rrggbb" or "#rrggbbaa". */
        private val COLOUR = Regex("^#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?$")

        /**
         * Checks capture's nodes against the contract a second time, so a capture bug can't leak anything: known
         * kinds with finite, positive sizes only; colours only in the contract's form; text only on "text" nodes,
         * only when [maskText] is off, at most 200 characters; at most 400 nodes; numbers rounded to 0.1.
         */
        fun clean(nodes: List<ReplayNode>, maskText: Boolean): List<ReplayNode> {
            val out = ArrayList<ReplayNode>()
            for (n in nodes) {
                if (out.size >= MAX_NODES) break
                val x = round(n.x)
                val y = round(n.y)
                val w = round(n.w)
                val h = round(n.h)
                if (n.k !in KINDS || x == null || y == null || w == null || h == null || w <= 0 || h <= 0) continue
                out.add(
                    ReplayNode(
                        n.k, x, y, w, h,
                        bg = n.bg?.takeIf { COLOUR.matches(it) },
                        fg = n.fg?.takeIf { COLOUR.matches(it) },
                        r = n.r?.let(::round)?.takeIf { it > 0 },
                        fs = n.fs?.let(::round)?.takeIf { it > 0 },
                        tx = if (n.k == "text" && !maskText) n.tx?.takeIf { it.isNotEmpty() }?.take(MAX_TEXT) else null,
                        uncut = n.uncut,
                    ),
                )
            }
            return out
        }

        /** [v] rounded to one decimal place, or null when it isn't a finite number. */
        fun round(v: Double): Double? = if (v.isFinite()) Math.round(v * 10.0) / 10.0 else null

        /** [nodes] as the contract's JSON list (optional fields only when present). */
        private fun nodesJson(nodes: List<ReplayNode>): JSONArray {
            val list = JSONArray()
            for (n in nodes) {
                val o = JSONObject().put("k", n.k).put("x", n.x).put("y", n.y).put("w", n.w).put("h", n.h)
                n.bg?.let { o.put("bg", it) }
                n.fg?.let { o.put("fg", it) }
                n.r?.let { o.put("r", it) }
                n.fs?.let { o.put("fs", it) }
                n.tx?.let { o.put("tx", it) }
                list.put(o)
            }
            return list
        }
    }

    /** A chunk waiting to be uploaded: its body, its session, whether it was tried once and when it may be retried. */
    private class Outgoing(val body: JSONObject, val sid: String) {
        /** True once one try failed (offline, 408, 429, 5xx); a second failure drops the chunk. */
        var tried = false
        /** When the retry may be sent, ms epoch. */
        var notBefore = 0L
    }

    /** The chunk being filled: its frames, taps, when its first frame was taken and its size in bytes so far. */
    private class OpenChunk(val started: Long) {
        val frames = JSONArray()
        val taps = JSONArray()
        var bytes = 0
    }

    /**
     * The last frame kept: the frame as sent, its size in bytes, when it was taken, the screen's name and the settings
     * it was last seen with (under others the screen may look different).
     */
    private class StillFrame(
        val frame: JSONObject,
        val bytes: Int,
        val at: Long,
        val screen: String,
        var settings: ReplaySettings,
    )

    /** The recording of one session in this app run: start time ("st") and the next chunk's number ("seq"). */
    private class Recording(val sid: String, val vid: String, val st: Long) {
        var seq = 0
    }

    private var site = ""
    private var app = ""
    private var endpoint = ""
    /** The site's settings; also read on the main thread ([tapSettings]). */
    @Volatile
    private var settings: ReplaySettings? = null
    /** True once the site answered in this run: settings kept from an earlier one don't allow taps. */
    private var answered = false
    private var consent = false
    private var optedOut = false
    /** True after a 404: the route is off, so nothing more is recorded in this app run. */
    private var stoppedForRun = false
    /** Sessions a 410 (or the 300-chunk limit) stopped in this app run. */
    private val stoppedSessions = HashSet<String>()
    /** True while the app is on screen; capture pauses in the background. */
    private var active = true
    private var screenName = ""
    private var screenW = 0.0
    private var screenH = 0.0
    /** This app launch's "tab" ID: 8 hexadecimal characters, new per launch. */
    private val tab = randomHex(8)
    private var recording: Recording? = null
    /** The chunk being filled; also read on the main thread ([wantsTaps]). */
    @Volatile
    private var open: OpenChunk? = null
    private val unsent = ArrayDeque<Outgoing>()
    private var lastCapture = Long.MIN_VALUE / 2
    /** The last frame kept (screen name and nodes as text), to skip a frame when nothing changed. */
    private var lastKey = ""
    /**
     * The same frame as it was sent, for a tap on a screen that has stood still since its chunk was closed; also read
     * on the main thread ([tapSettings]).
     */
    @Volatile
    private var still: StillFrame? = null
    /** Bumped whenever the buffer is dropped, so a capture in flight can tell its result is stale. */
    private var generation = 0

    /** Number of chunks waiting to be uploaded (for tests). */
    val unsentChunks: Int get() = unsent.size

    /** The settings to read the screen with for a tap, or null when no tap could be kept. Safe on any thread. */
    val tapSettings: ReplaySettings? get() = settings?.takeIf { open != null || still != null }

    /** This launch's "tab" ID (for tests). */
    val tabId: String get() = tab

    /**
     * Sets the site, app and host and, when [saved] is given (the first configure of the app run), the settings
     * and consent kept from earlier runs. A different site or app drops what was recorded for the old one.
     */
    fun configure(site: String, app: String, host: String, saved: Pair<ReplaySettings?, Boolean>? = null) {
        if (this.site.isNotEmpty() && (site != this.site || app != this.app)) drop()
        if (site != this.site) {
            // The old site's settings don't say what this one shows.
            answered = false
            settings = settings?.copy(maskText = true, outlines = false)
        }
        this.site = site
        this.app = app
        endpoint = "$host/v1/app/replay"
        if (saved != null) {
            // Text stays hidden, and Compose grey, until the site answers in this run: it may have been switched off since.
            settings = saved.first?.copy(maskText = true, outlines = false)
            consent = saved.second
        }
    }

    /** True when replay could record now (configured, settings on, consent given, not opted out or stopped). */
    val wanted: Boolean
        get() = site.isNotEmpty() && consent && !optedOut && !stoppedForRun && settings?.on == true

    /**
     * Takes the "replay" object of a 2xx /v1/app answer (null: the answer had none, so replay is off): keeps it
     * in memory and on disk. Off stops recording at once and drops what wasn't sent.
     */
    fun applySettings(raw: JSONObject?) {
        val next = ReplaySettings.parse(raw)
        settings = next
        answered = true
        prefs.saveSettings(next?.toSaved())
        if (next == null || !next.on) drop()
    }

    /** The app's consent: true allows recording (kept on disk); false stops it at once and drops the buffer. */
    fun setConsent(consent: Boolean) {
        this.consent = consent
        prefs.saveConsent(consent)
        if (!consent) drop()
    }

    /** The app's opt-out: true stops recording at once and drops the buffer; false allows it again. */
    fun setOptedOut(out: Boolean) {
        optedOut = out
        if (out) drop()
    }

    /** The events' reset(): drops the buffer (the next session, with a new visitor, gets a new recording). */
    fun reset() {
        drop()
        recording = null
    }

    /** The screen the app shows now (the name passed to `Analytics.screen`), at most 100 characters. */
    fun setScreen(name: String) {
        screenName = name.take(MAX_SCREEN)
    }

    /** True while the app is on screen; capture pauses in the background. */
    fun setActive(active: Boolean) {
        this.active = active
    }

    /**
     * A finger that went down at ([x], [y]) points at time [at], with [screen] as it was at that moment. Kept only
     * while a chunk is being recorded (at most [MAX_TAPS] per chunk) and only when it can't give away what was typed:
     * a tap on anything grey (a keypad, a private area, a web view), or on a screen that was cut short, is dropped.
     */
    fun addTap(x: Double, y: Double, at: Long, screen: ReplaySnapshot) {
        val before = open
        val outlined = screen.outlines.isNotEmpty()
        if (!answered || (outlined && settings?.outlines != true) || !ReplayPrivacy.tapAllowed(screen, x, y)) return
        val px = round(x) ?: return
        val py = round(y) ?: return
        if (!recordingNow() || open !== before) return
        if (at < (recording?.st ?: return)) return // from before this recording began
        val chunk = before ?: reopen(at) ?: return
        if (chunk.taps.length() >= MAX_TAPS) return
        val tap = JSONObject().put("at", at).put("x", px).put("y", py)
        // Marks a tap judged by an outline: its frame may be in an earlier chunk.
        if (outlined) tap.put("ol", 1)
        chunk.taps.put(tap)
    }

    /**
     * The timer's step (about once a second): closes a chunk that is due, uploads what may be uploaded, then
     * captures a frame when a second has passed since the last one.
     */
    fun tick() {
        val chunk = open
        if (chunk != null && (chunk.frames.length() >= MAX_FRAMES || clock() - chunk.started >= CHUNK_MS)) close()
        upload()
        if (active && clock() - lastCapture >= CAPTURE_MS) captureFrame()
    }

    /** Going to the background (or the app's flush()): closes the open chunk and uploads what may be uploaded now. */
    fun flush() {
        close()
        upload()
    }

    /** Drops every unsent frame, tap and chunk. A session recorded again later goes on with its next seq. */
    private fun drop() {
        generation += 1
        open = null
        unsent.clear()
        lastKey = ""
        still = null
    }

    /** True when the session the events are in now may be recorded; starts its recording when it is new. */
    private fun recordingNow(): Boolean {
        val s = settings ?: return false
        if (!wanted) return false
        val (sid, vid) = session()
        if (sid.isEmpty() || vid == null || sid in stoppedSessions) return false
        if (!replaySampled(sid, s.sample)) return false
        if (recording?.sid != sid) {
            // A new session: what was recorded under the last one is still sent under it.
            close()
            recording = Recording(sid, vid, clock())
            lastKey = ""
            still = null
        }
        return true
    }

    /** Asks the capture code for a frame and keeps it when the screen changed. */
    private fun captureFrame() {
        if (!recordingNow()) return
        val asked = settings ?: return
        val gen = generation
        lastCapture = clock()
        val shot = try {
            capture(asked)
        } catch (_: Exception) {
            null
        } ?: return
        // Consent withdrawn, opted out or reset while the screen was being read: the frame is thrown away.
        if (gen != generation || !recordingNow()) return
        val s = settings ?: return
        if (shot.outlines.isNotEmpty() && !s.outlines) return // switched off meanwhile
        // Too much on it to look for keypads: one grey box, like a screen that was cut short.
        val nodes = ReplayPrivacy.hideKeypads(clean(shot.nodes, s.maskText))
            ?: listOf(ReplayNode("grey", 0.0, 0.0, shot.width, shot.height))
        screenW = round(shot.width) ?: 0.0
        screenH = round(shot.height) ?: 0.0
        val n = nodesJson(nodes)
        val outlined = shot.outlines.isNotEmpty()
        val key = "$screenName\u0000$outlined$n"
        if (key == lastKey) {
            still?.settings = s // it looks the same under these
            return
        }
        lastKey = key
        still = null
        val at = clock()
        val frame = JSONObject().put("at", at).put("s", screenName).put("n", n)
        // Marks a frame that shows Compose as outlines, so the service can take them out when the site turned them off.
        if (outlined) frame.put("ol", 1)
        val bytes = frame.toString().toByteArray(Charsets.UTF_8).size + 1
        val room = MAX_BODY - HEADER_ROOM
        if (bytes > room) return // one frame bigger than a chunk may be: skipped
        if ((open?.bytes ?: 0) + bytes > room) close()
        if (recording == null) return
        val chunk = open ?: OpenChunk(at).also { open = it }
        chunk.frames.put(frame)
        chunk.bytes += bytes
        still = StillFrame(frame, bytes, at, screenName, s)
        if (chunk.frames.length() >= MAX_FRAMES) close()
    }

    /**
     * Opens a chunk for a tap at time [at] on a screen that hasn't changed since its chunk was closed: it starts with
     * that same frame again, because a chunk needs one. Null when there is none, or when the app has gone to another
     * screen or the site changed its settings since (the next frame isn't taken yet).
     */
    private fun reopen(at: Long): OpenChunk? {
        val last = still ?: return null
        if (at < last.at || last.settings != settings || last.screen != screenName) return null
        val chunk = OpenChunk(clock())
        val frame = JSONObject()
        for (key in last.frame.keys()) frame.put(key, last.frame.get(key))
        chunk.frames.put(frame.put("at", at))
        chunk.bytes = last.bytes
        open = chunk
        return chunk
    }

    /** Turns the open chunk into an upload, keeping at most [MAX_UNSENT]; stops the recording after seq 299. */
    private fun close() {
        val chunk = open
        val rec = recording
        open = null
        if (chunk == null || rec == null || chunk.frames.length() == 0 || rec.seq >= MAX_SEQ) return
        val seq = rec.seq
        rec.seq += 1
        if (rec.seq >= MAX_SEQ) {
            stoppedSessions.add(rec.sid)
            still = null
        }
        val body = JSONObject().put("wv", 1).put("site", site).put("app", app).put("sid", rec.sid)
            .put("vid", rec.vid).put("tab", tab).put("seq", seq).put("st", rec.st).put("os", "Android")
            .put("lib", "android").put("sv", "1.6.0").put("sw", screenW).put("sh", screenH)
            .put("frames", chunk.frames).put("taps", chunk.taps)
        unsent.addLast(Outgoing(body, rec.sid))
        while (unsent.size > MAX_UNSENT) unsent.removeFirst()
    }

    /**
     * Uploads waiting chunks in order, as long as the first one may be tried now. Answers: 2xx done; 410 stop this
     * session and drop the buffer; 404 stop for this app run; 400/413 drop the chunk; no answer, 408, 429 or 5xx
     * retry once after 10 s (or the Retry-After, at most an hour), then drop; any other answer drops the chunk.
     */
    private fun upload() {
        while (unsent.isNotEmpty()) {
            val item = unsent.first()
            val now = clock()
            if (now < item.notBefore) return
            if (item.body.toString().toByteArray(Charsets.UTF_8).size > MAX_BODY) {
                unsent.removeFirst()
                continue
            }
            val answer = try {
                send(endpoint, item.body)
            } catch (_: Exception) {
                null
            }
            val code = answer?.code
            if (code == 410) {
                stoppedSessions.add(item.sid)
                drop()
                return
            }
            if (code == 404) {
                stoppedForRun = true
                drop()
                return
            }
            if ((code == null || code == 408 || code == 429 || code >= 500) && !item.tried) {
                item.tried = true
                val asked = (answer?.retryAfterMs ?: 0L).coerceIn(0L, MAX_RETRY_AFTER_MS)
                item.notBefore = now + maxOf(RETRY_MS, asked)
                return
            }
            unsent.removeFirst()
        }
    }
}
