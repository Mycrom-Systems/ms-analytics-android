// Unit tests for the replay controller (Replay.kt), the same cases as the React Native SDK's replay tests: when it
// records (settings, consent, sampling, opt-out), cadence and chunking, the chunk body's fields, the in-memory
// buffer, every upload answer the contract lists, and the shared sampling hash vectors. A fake clock, a fake capture
// and a fake sender stand in for the device.
package com.metricsensei.analytics

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The replay controller's tests; see the file comment. */
class ReplayTest {
    /** One request the fake sender received. */
    private data class Sent(val url: String, val body: JSONObject)

    /** Session IDs with known buckets: "0"x32 is bucket 42, "f"x32 is bucket 86 (hash_vectors.json). */
    private val sid42 = "0".repeat(32)
    private val sid86 = "f".repeat(32)
    private val vid = "a".repeat(32)
    private val on = JSONObject().put("on", true).put("sample", 100).put("maskText", false)

    private var now = 1_700_000_000_000L
    private var sid = sid42
    private var captures = 0
    private var counter = 0
    /** Whether the last capture was asked for outlines. */
    private var askedOutlines: Boolean? = null
    /** What the fake capture returns next; a function so each call can differ. */
    private var frame: () -> ReplaySnapshot? = { screenWith("label ${counter++}") }
    private val sent = mutableListOf<Sent>()
    /** What the fake service answers; null means offline. */
    private var answer: Answer? = Answer(202, null, """{"ok":true}""")
    /** The fake preferences: the last saved settings text and consent ("unset" before any save). */
    private var savedSettings: String? = "unset"
    private var savedConsent: Boolean? = null
    private lateinit var replay: ReplayController

    /** A screen with one text node whose text is [label], so a new label is a changed screen. */
    private fun screenWith(label: String) = ReplaySnapshot(
        listOf(
            ReplayNode("box", 0.0, 0.0, 390.0, 844.0, bg = "#ffffff"),
            ReplayNode("text", 16.0, 60.0, 200.0, 20.0, fg = "#111111", fs = 17.0, tx = label),
        ),
        390.0,
        844.0,
    )

    /** A controller with this test's fakes, configured with [settings] and [consent] as if kept from an earlier run. */
    private fun make(settings: ReplaySettings?, consent: Boolean): ReplayController {
        val r = ReplayController(
            clock = { now },
            capture = {
                captures += 1
                askedOutlines = it.outlines
                frame()
            },
            send = { url, body ->
                sent.add(Sent(url, JSONObject(body.toString())))
                answer
            },
            session = { sid to vid },
            prefs = object : ReplayPrefs {
                override fun saveSettings(text: String?) { savedSettings = text }
                override fun saveConsent(consent: Boolean) { savedConsent = consent }
            },
            randomHex = { n -> "1".repeat(n) },
        )
        r.configure("MS-APP00001", "com.acme.shop", "https://h", settings to consent)
        settings?.let { r.applySettings(JSONObject(it.toSaved())) } // the site's answer in this run
        r.setScreen("Home")
        return r
    }

    /** Settings as the service would send them. */
    private fun settings(sample: Int, maskText: Boolean = false) =
        ReplaySettings.parse(JSONObject().put("on", true).put("sample", sample).put("maskText", maskText))

    /** Runs [seconds] timer ticks, one second apart. */
    private fun run(seconds: Int) {
        repeat(seconds) {
            replay.tick()
            now += 1000
        }
    }

    /** The bodies sent with sequence number [seq]. */
    private fun withSeq(seq: Int) = sent.filter { it.body.getInt("seq") == seq }

    @Before
    fun setUp() {
        replay = make(ReplaySettings.parse(on), true)
    }

    @Test
    fun `a chunk goes out after 10 seconds with exactly the contract's fields`() {
        run(11)
        val (url, body) = sent.single()
        assertEquals("https://h/v1/app/replay", url)
        assertEquals(
            setOf("app", "frames", "lib", "os", "seq", "sh", "sid", "site", "st", "sv", "sw", "tab", "taps", "vid", "wv"),
            body.keySet(),
        )
        assertEquals(1, body.getInt("wv"))
        assertEquals("MS-APP00001", body.getString("site"))
        assertEquals("com.acme.shop", body.getString("app"))
        assertEquals(sid42, body.getString("sid"))
        assertEquals(vid, body.getString("vid"))
        assertEquals("11111111", body.getString("tab"))
        assertEquals(0, body.getInt("seq"))
        assertEquals(1_700_000_000_000L, body.getLong("st"))
        assertEquals("Android", body.getString("os"))
        assertEquals("android", body.getString("lib"))
        assertEquals("1.6.0", body.getString("sv"))
        assertEquals(390.0, body.getDouble("sw"), 0.0)
        assertEquals(844.0, body.getDouble("sh"), 0.0)
        val frames = body.getJSONArray("frames")
        assertEquals(10, frames.length())
        val f0 = frames.getJSONObject(0)
        assertEquals(setOf("at", "n", "s"), f0.keySet())
        assertEquals("Home", f0.getString("s"))
        assertTrue(frames.getJSONObject(1).getLong("at") >= f0.getLong("at") + 1000)
        val text = f0.getJSONArray("n").getJSONObject(1)
        assertEquals(setOf("k", "x", "y", "w", "h", "fg", "fs", "tx"), text.keySet())
    }

    @Test
    fun `consent off - nothing is captured or sent`() {
        replay = make(ReplaySettings.parse(on), false)
        run(30)
        assertEquals(0, captures)
        assertTrue(sent.isEmpty())
        assertFalse(replay.wanted)
    }

    @Test
    fun `first launch (no settings yet) records nothing until an answer says on`() {
        replay = make(null, true)
        run(15)
        assertEquals(0, captures)
        replay.applySettings(on)
        assertEquals(ReplaySettings(true, 100.0, false), ReplaySettings.fromSaved(savedSettings))
        run(11)
        assertTrue(captures > 0)
        assertEquals(1, sent.size)
    }

    @Test
    fun `an answer without replay (or with on false) stops at once and drops the buffer`() {
        run(5)
        replay.applySettings(null)
        assertNull(savedSettings)
        run(20)
        assertTrue(sent.isEmpty())
        replay.applySettings(on)
        run(5)
        replay.applySettings(JSONObject().put("on", false).put("sample", 100))
        replay.flush()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `setReplayConsent(false) stops at once, drops the unsent chunks and is kept`() {
        answer = null // offline: chunks wait in memory
        run(25)
        assertTrue(replay.unsentChunks > 0)
        replay.setConsent(false)
        assertEquals(false, savedConsent)
        assertEquals(0, replay.unsentChunks)
        val before = captures
        answer = Answer(202)
        run(30)
        assertEquals(before, captures)
        sent.clear()
        replay.flush()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `opt-out and reset drop the buffer`() {
        answer = null
        run(25)
        replay.setOptedOut(true)
        assertEquals(0, replay.unsentChunks)
        val before = captures
        run(5)
        assertEquals(before, captures)
        replay.setOptedOut(false)
        run(25)
        assertTrue(replay.unsentChunks > 0)
        replay.reset()
        assertEquals(0, replay.unsentChunks)
    }

    @Test
    fun `a frame captured while consent was withdrawn is thrown away`() {
        frame = {
            replay.setConsent(false)
            screenWith("late")
        }
        run(1)
        replay.setConsent(true)
        frame = { null }
        replay.flush()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `sampling - a session is recorded only when bucket of r + sid is below sample`() {
        replay = make(settings(42), true) // sid42's bucket is 42: not recorded
        run(12)
        assertEquals(0, captures)
        replay = make(settings(43), true)
        run(12)
        assertEquals(1, sent.size)
        sent.clear()
        sid = sid86 // a new session with bucket 86: not recorded at 43
        val before = captures
        run(12)
        assertEquals(before, captures)
    }

    @Test
    fun `frames are kept at most once a second and only when the screen changed`() {
        frame = { screenWith("same") }
        run(11)
        assertEquals(11, captures)
        assertEquals(1, sent[0].body.getJSONArray("frames").length())
        replay.tick() // same second as the last tick: no capture
        replay.tick()
        assertEquals(12, captures)
        replay.setScreen("Cart") // a new screen name is a change even with the same nodes
        now += 1000
        replay.tick()
        replay.flush()
        assertEquals("Cart", sent[1].body.getJSONArray("frames").getJSONObject(0).getString("s"))
    }

    @Test
    fun `410 stops this session and drops the buffer, a new session records again`() {
        answer = null
        run(11) // chunk 0 waits for its retry
        answer = Answer(410, null, """{"stop":true}""")
        run(11) // the retry gets 410
        assertEquals(0, replay.unsentChunks)
        val n = sent.size
        val before = captures
        run(25)
        assertEquals(before, captures)
        assertEquals(n, sent.size)
        answer = Answer(202)
        sid = "1".repeat(32) // the bucket of "r111..." is below 100
        run(11)
        assertEquals(n + 1, sent.size)
        assertEquals(0, sent[n].body.getInt("seq"))
        assertEquals("1".repeat(32), sent[n].body.getString("sid"))
    }

    @Test
    fun `404 stops replay for this app run`() {
        answer = Answer(404)
        run(11)
        assertEquals(1, sent.size)
        assertFalse(replay.wanted)
        sid = "1".repeat(32)
        run(30)
        assertEquals(1, sent.size)
    }

    @Test
    fun `400 and 413 drop just that chunk`() {
        answer = Answer(413)
        run(11)
        assertEquals(0, replay.unsentChunks)
        answer = Answer(400)
        run(10)
        assertEquals(0, replay.unsentChunks)
        answer = Answer(202)
        run(10)
        assertEquals(3, sent.size)
        assertEquals(2, sent[2].body.getInt("seq"))
    }

    @Test
    fun `no answer, 408, 429 or 5xx - one retry after 10 s (or Retry-After), then the chunk is dropped`() {
        answer = Answer(503)
        run(11)
        assertEquals(1, sent.size)
        assertEquals(1, replay.unsentChunks)
        run(9) // the retry waits 10 s
        assertEquals(1, withSeq(0).size)
        run(2)
        assertEquals(2, withSeq(0).size) // retried once
        run(30)
        assertEquals(2, withSeq(0).size) // and then dropped

        for (code in listOf(null, 408)) {
            replay = make(ReplaySettings.parse(on), true)
            sent.clear()
            answer = code?.let { Answer(it) }
            run(11)
            run(11)
            run(11)
            assertEquals(2, withSeq(0).size)
        }

        replay = make(ReplaySettings.parse(on), true)
        sent.clear()
        answer = Answer(429, 20_000L)
        run(11)
        answer = Answer(202)
        run(15)
        assertEquals(1, withSeq(0).size) // Retry-After not over yet
        run(10)
        assertEquals(2, withSeq(0).size)
    }

    @Test
    fun `a Retry-After longer than an hour is capped`() {
        answer = Answer(503, 24 * 3600 * 1000L)
        run(11)
        answer = Answer(202)
        now += ReplayController.MAX_RETRY_AFTER_MS
        replay.flush()
        assertEquals(2, withSeq(0).size)
    }

    @Test
    fun `at most 3 unsent chunks are kept in memory, the oldest dropped`() {
        answer = Answer(503, 3_600_000L) // the first chunk blocks the line for an hour
        run(60)
        assertEquals(ReplayController.MAX_UNSENT, replay.unsentChunks)
    }

    @Test
    fun `background flush sends the open chunk at once`() {
        run(3)
        assertTrue(sent.isEmpty())
        replay.setActive(false)
        replay.flush()
        assertEquals(1, sent.size)
        assertEquals(3, sent[0].body.getJSONArray("frames").length())
        val before = captures
        run(5) // paused while in the background
        assertEquals(before, captures)
    }

    @Test
    fun `the recording stops after seq 299`() {
        repeat(305) {
            run(1)
            replay.flush()
        }
        val seqs = sent.map { it.body.getInt("seq") }
        assertEquals(299, seqs.max())
        assertEquals(300, seqs.size)
    }

    @Test
    fun `a new session starts a new recording at seq 0 with its own start time`() {
        run(11)
        sid = "1".repeat(32)
        val start = now
        run(11)
        val last = sent.last().body
        assertEquals("1".repeat(32), last.getString("sid"))
        assertEquals(0, last.getInt("seq"))
        assertEquals(start, last.getLong("st"))
    }

    @Test
    fun `the tab ID is the same for every chunk of a launch and a new launch gets a new one`() {
        var n = 0
        val ids = (1..2).map {
            ReplayController({ now }, { null }, { _, _ -> null }, { sid to vid },
                object : ReplayPrefs {
                    override fun saveSettings(text: String?) {}
                    override fun saveConsent(consent: Boolean) {}
                },
                { len -> (n++).toString().repeat(len) }).tabId
        }
        assertEquals(listOf("00000000", "11111111"), ids)
        run(11)
        run(10)
        assertEquals(setOf("11111111"), sent.map { it.body.getString("tab") }.toSet())
    }

    /** A finger going down now at ([x], [y]) on [screen]. */
    private fun tap(x: Double, y: Double, screen: ReplaySnapshot = screenWith("tapped")) = replay.addTap(x, y, now, screen)

    /** A screen of [nodes] over a white background. */
    private fun screenOf(nodes: List<ReplayNode>, whole: Boolean = true) =
        ReplaySnapshot(listOf(ReplayNode("box", 0.0, 0.0, 390.0, 844.0, bg = "#ffffff")) + nodes, 390.0, 844.0, whole)

    /** A PIN pad: 1 to 9 in three rows and the 0 under the 8; the key [pressed] is darker. */
    private fun pad(pressed: Int = -1) = List(10) { i ->
        val column = if (i == 9) 1 else i % 3
        val colour = if (i == pressed) "#999999" else "#eeeeee"
        ReplayNode("box", 45.0 + column * 110, 400.0 + i / 3 * 90, 80.0, 80.0, bg = colour)
    }

    /** The taps of the first chunk sent, as x positions. */
    private fun sentTaps(): List<Double> {
        replay.flush()
        val taps = sent[0].body.getJSONArray("taps")
        return List(taps.length()) { taps.getJSONObject(it).getDouble("x") }
    }

    @Test
    fun `taps on a PIN pad are dropped, also when it opened after the last frame`() {
        run(2)
        tap(85.0, 440.0, screenOf(pad()))
        tap(195.0, 710.0, screenOf(pad())) // the 0
        tap(200.0, 100.0, screenOf(pad())) // beside the pad: kept
        assertEquals(listOf(200.0), sentTaps())
    }

    @Test
    fun `a tap on a screen that stood still past its chunk is kept, with that screen`() {
        frame = { screenOf(pad()) }
        run(30)
        assertEquals("a still screen makes one chunk", 1, sent.size)
        assertNotNull(replay.tapSettings)
        tap(85.0, 440.0, screenOf(pad())) // on the pad: dropped, and makes no chunk
        replay.flush()
        assertEquals(1, sent.size)
        val at = now
        tap(200.0, 100.0, screenOf(pad()))
        tap(201.0, 100.0, screenOf(pad()))
        replay.flush()
        assertEquals(listOf(0, 1), sent.map { it.body.getInt("seq") })
        val first = sent[0].body.getJSONArray("frames").getJSONObject(0)
        val again = sent[1].body.getJSONArray("frames")
        assertEquals(1, again.length())
        assertEquals(at, again.getJSONObject(0).getLong("at"))
        assertEquals(first.getJSONArray("n").toString(), again.getJSONObject(0).getJSONArray("n").toString())
        assertTrue("the frame sent earlier keeps its time", first.getLong("at") < at)
        assertEquals(2, sent[1].body.getJSONArray("taps").length())
    }

    @Test
    fun `a still screen isn't repeated for a tap on another screen or under other settings`() {
        frame = { screenOf(emptyList()) }
        run(30)
        replay.setScreen("Next") // its first frame isn't taken yet
        tap(100.0, 100.0, screenOf(emptyList()))
        replay.setScreen("Home")
        replay.applySettings(JSONObject().put("on", true).put("sample", 100).put("maskText", true))
        tap(101.0, 100.0, screenOf(emptyList()))
        replay.setConsent(false)
        assertNull(replay.tapSettings)
        replay.setConsent(true)
        tap(102.0, 100.0, screenOf(emptyList()))
        replay.flush()
        assertEquals(1, sent.size)
    }

    @Test
    fun `taps on a private area, on a screen cut short or from before the recording are dropped`() {
        run(2)
        tap(100.0, 100.0, screenOf(listOf(ReplayNode("grey", 50.0, 50.0, 100.0, 100.0))))
        tap(101.0, 100.0, screenOf(emptyList(), whole = false))
        replay.addTap(102.0, 100.0, now - 60_000, screenOf(emptyList()))
        tap(103.0, 100.0, screenOf(emptyList()))
        assertEquals(listOf(103.0), sentTaps())
    }

    @Test
    fun `a PIN pad is one grey box in the frame, so a pressed key never shows`() {
        frame = { screenOf(pad()) }
        run(2)
        frame = { screenOf(pad(pressed = 4)) }
        run(2)
        replay.flush()
        val frames = sent[0].body.getJSONArray("frames")
        assertEquals(1, frames.length())
        val n = frames.getJSONObject(0).getJSONArray("n")
        assertEquals(listOf("box", "grey"), List(n.length()) { n.getJSONObject(it).getString("k") })
    }

    @Test
    fun `no tap is kept before the site answered in this run`() {
        replay = make(null, true)
        replay.configure("MS-APP00001", "com.acme.shop", "https://h", settings(100) to true) // from an earlier run
        run(2)
        tap(100.0, 100.0)
        replay.applySettings(JSONObject().put("on", true).put("sample", 100))
        tap(200.0, 100.0)
        assertEquals(listOf(200.0), sentTaps())
    }

    @Test
    fun `an outline and its taps are marked, and stop with the setting and the site`() {
        /** A screen that is one outline of a button. */
        fun outlined(): ReplaySnapshot {
            val area = ReplayNode("box", 0.0, 0.0, 390.0, 844.0)
            val key = ReplayNode("text", 80.0, 80.0, 64.0, 40.0, uncut = listOf(81.0, 80.0, 50.0 + captures, 40.0))
            return ReplaySnapshot(listOf(area, key), 390.0, 844.0, outlines = listOf(ReplayOutline(area, listOf(key))))
        }
        val answer = { outlines: Boolean ->
            JSONObject().put("on", true).put("sample", 100).put("maskText", false).put("outlines", outlines)
        }
        replay = make(settings(100), true)
        frame = { outlined() }
        run(1) // the setting is off: such a frame isn't kept
        replay.applySettings(answer(true))
        run(3)
        replay.addTap(100.0, 100.0, now, outlined())
        replay.addTap(200.0, 400.0, now, outlined()) // on nothing the outline shows
        replay.applySettings(answer(false))
        replay.addTap(101.0, 100.0, now, outlined())
        replay.flush()
        val body = sent.single().body
        val frames = body.getJSONArray("frames")
        assertEquals(1, frames.length()) // where a hidden text really ends changed each time, and made no new frame
        assertEquals(1, frames.getJSONObject(0).getInt("ol"))
        val taps = body.getJSONArray("taps")
        assertEquals(1, taps.length())
        assertEquals(100.0, taps.getJSONObject(0).getDouble("x"), 0.0)
        assertEquals(1, taps.getJSONObject(0).getInt("ol"))
        // Another site: outlines and text wait for its own answer.
        replay.applySettings(answer(true))
        replay.configure("MS-APP00002", "com.acme.shop", "https://h")
        run(2)
        replay.flush()
        assertEquals(1, sent.size)
    }

    /** [n] labels in no order at all: every row asks for another grid, the most work there is. */
    private fun jumble(n: Int): List<ReplayNode> {
        val random = java.util.Random(7)
        return List(n) {
            ReplayNode("text", random.nextDouble() * 300, random.nextDouble() * 800, 10 + random.nextDouble() * 80, 16.0)
        }
    }

    @Test
    fun `a screen with too much to look through for keypads is grey and keeps no tap`() {
        assertNull(ReplayPrivacy.hideKeypads(jumble(400)))
        frame = { screenOf(jumble(390)) }
        run(2)
        tap(200.0, 100.0, screenOf(jumble(390)))
        assertEquals(emptyList<Double>(), sentTaps())
        val nodes = sent[0].body.getJSONArray("frames").getJSONObject(0).getJSONArray("n")
        assertEquals(listOf("grey"), List(nodes.length()) { nodes.getJSONObject(it).getString("k") })
    }

    @Test
    fun `a key alone on the very edge of its column doesn't stop the search`() {
        val keys = List(9) { ReplayNode("box", 20.4 + it % 3 * 100, 70.0 + it / 3 * 80, 80.0, 60.0) }
        val nodes = ReplayPrivacy.hideKeypads(keys + ReplayNode("box", 28.4, 310.0, 80.0, 60.0))!!
        assertFalse(ReplayPrivacy.tapAllowed(nodes, 60.0, 100.0))
    }

    @Test
    fun `the shared cases of which taps are kept`() {
        val cases = JSONObject(javaClass.classLoader!!.getResource("tap_vectors.json")!!.readText()).getJSONArray("cases")
        assertTrue(cases.length() >= 10)
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val list = case.getJSONArray("nodes")
            val nodes = ReplayPrivacy.hideKeypads(
                List(list.length()) {
                    val n = list.getJSONObject(it)
                    ReplayNode(n.getString("k"), n.getDouble("x"), n.getDouble("y"), n.getDouble("w"), n.getDouble("h"))
                },
            )!!
            val taps = case.getJSONArray("taps")
            for (j in 0 until taps.length()) {
                val t = taps.getJSONObject(j)
                val kept = ReplayPrivacy.tapAllowed(nodes, t.getDouble("x"), t.getDouble("y"))
                assertEquals("${case.getString("name")}: $t", t.getBoolean("keep"), kept)
            }
        }
    }

    @Test
    fun `taps are kept only while recording, in the chunk being filled`() {
        assertFalse(replay.tapSettings != null)
        tap(10.0, 10.0) // no open chunk yet: dropped
        run(2)
        assertTrue(replay.tapSettings != null)
        tap(100.04, 200.06)
        replay.flush()
        val taps = sent[0].body.getJSONArray("taps")
        assertEquals(1, taps.length())
        val tap = taps.getJSONObject(0)
        assertEquals(setOf("at", "x", "y"), tap.keySet())
        assertEquals(now, tap.getLong("at"))
        assertEquals(100.0, tap.getDouble("x"), 0.0)
        assertEquals(200.1, tap.getDouble("y"), 0.0)
    }

    @Test
    fun `maskText drops every text, and only text nodes ever carry tx`() {
        val raw = listOf(
            ReplayNode("text", 0.0, 0.0, 10.0, 10.0, tx = "Hello"),
            ReplayNode("input", 0.0, 0.0, 10.0, 10.0, tx = "typed secret"),
            ReplayNode("secure", 0.0, 0.0, 10.0, 10.0, tx = "password"),
            ReplayNode("grey", 0.0, 0.0, 10.0, 10.0, tx = "web"),
        )
        assertEquals(listOf("Hello", null, null, null), ReplayController.clean(raw, false).map { it.tx })
        assertTrue(ReplayController.clean(raw, true).all { it.tx == null })
    }

    @Test
    fun `text stays hidden after a launch until the site answers`() {
        replay = make(null, true)
        replay.configure("MS-APP00001", "com.acme.shop", "https://h", settings(100) to true)
        run(11)
        assertFalse(sent.single().body.toString().contains("label"))
        replay.applySettings(on)
        run(11)
        assertTrue(sent.last().body.toString().contains("label"))
    }

    @Test
    fun `Compose stays grey after a launch until the site answers`() {
        replay = make(null, true)
        replay.configure("MS-APP00001", "com.acme.shop", "https://h", settings(100)!!.copy(outlines = true) to true)
        run(1)
        assertEquals(false, askedOutlines)
        replay.applySettings(JSONObject(on.toString()).put("outlines", true))
        run(2)
        assertEquals(true, askedOutlines)
    }

    @Test
    fun `the site's maskText removes unmasked text from what is sent`() {
        replay = make(settings(100, maskText = true), true)
        run(11)
        assertFalse(sent.single().body.toString().contains("label"))
    }

    @Test
    fun `nodes keep only the contract's kinds, colours and limits`() {
        val many = (0 until 450).map { ReplayNode("box", it.toDouble(), 0.0, 1.0, 1.0) }
        assertEquals(400, ReplayController.clean(many, false).size)
        val odd = ReplayController.clean(
            listOf(
                ReplayNode("text", 1.234, 2.0, 3.0, 4.0, bg = "red", fg = "#00ff00", r = 4.0, fs = 12.0, tx = "x".repeat(300)),
                ReplayNode("script", 0.0, 0.0, 1.0, 1.0),
                ReplayNode("box", Double.NaN, 0.0, 1.0, 1.0),
                ReplayNode("box", 0.0, 0.0, 0.0, 1.0),
            ),
            false,
        )
        assertEquals(
            listOf(ReplayNode("text", 1.2, 2.0, 3.0, 4.0, fg = "#00ff00", r = 4.0, fs = 12.0, tx = "x".repeat(200))),
            odd,
        )
    }

    @Test
    fun `settings are read safely`() {
        assertNull(ReplaySettings.parse(null))
        assertEquals(
            ReplaySettings(true, 100.0, false),
            ReplaySettings.parse(JSONObject("""{"on":true,"sample":150,"maskText":false}""")),
        )
        // Wrong types never record more than asked: not on, sample 0, text masked.
        assertEquals(ReplaySettings(false, 0.0, true), ReplaySettings.parse(JSONObject("""{"on":"yes"}""")))
        assertNull(ReplaySettings.fromSaved("{not json"))
        assertNull(ReplaySettings.fromSaved(null))
        val s = ReplaySettings(true, 25.0, false)
        assertEquals(s, ReplaySettings.fromSaved(s.toSaved()))
    }

    @Test
    fun `a chunk body stays under 256 KB`() {
        val big = "é".repeat(150)
        frame = {
            ReplaySnapshot(
                (0 until 400).map { ReplayNode("text", it.toDouble(), counter.toDouble(), 10.0, 10.0, tx = big + counter++) },
                390.0,
                844.0,
            )
        }
        run(11)
        replay.flush()
        assertTrue(sent.size > 1)
        for (s in sent) assertTrue(s.body.toString().toByteArray(Charsets.UTF_8).size <= ReplayController.MAX_BODY)
    }

    @Test
    fun `the sampling hash matches the shared vectors`() {
        val text = javaClass.classLoader!!.getResource("hash_vectors.json")!!.readText()
        val vectors = JSONObject(text).getJSONArray("vectors")
        assertTrue(vectors.length() >= 10)
        for (i in 0 until vectors.length()) {
            val v = vectors.getJSONObject(i)
            assertEquals(v.getString("text"), v.getInt("bucket"), replayBucket(v.getString("text")))
        }
        assertTrue(replaySampled(sid42, 43.0))
        assertFalse(replaySampled(sid42, 42.0))
        assertFalse(replaySampled(sid42, Double.NaN))
        assertTrue(replaySampled(sid86, 150.0))
    }
}
