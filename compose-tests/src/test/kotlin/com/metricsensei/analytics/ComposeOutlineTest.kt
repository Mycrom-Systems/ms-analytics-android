// What Jetpack Compose screens become in session replay, on real Compose: which words may leave the phone, that typed
// text never shows in any way, and which taps are kept.
package com.metricsensei.analytics

import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.view.ViewGroup.LayoutParams
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.Button
import androidx.compose.material.Checkbox
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
class ComposeOutlineTest {
    private lateinit var activity: ComponentActivity

    /** Stops the clock: the first read on a cold JVM is slow, and these tests aren't about time. */
    @Before
    fun stopClock() {
        ComposeOutline.clock = { 0L }
    }

    /** Gives the real clock back. */
    @After
    fun startClock() {
        ComposeOutline.clock = System::nanoTime
    }

    /** Shows [content] and returns what replay reads. */
    private fun read(maskText: Boolean = false, outlines: Boolean = true, content: @Composable () -> Unit): ReplaySnapshot {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(android.R.style.Theme_Material_Light_NoActionBar)
        controller.setup().windowFocusChanged(true)
        activity.setContent(content = content)
        ShadowLooper.idleMainLooper()
        return again(maskText, outlines)
    }

    /** What replay reads of the screen already shown. */
    private fun again(maskText: Boolean = false, outlines: Boolean = true): ReplaySnapshot {
        ShadowLooper.idleMainLooper()
        return ReplayCapture.capture(activity, maskText, outlines)!!
    }

    /** The nodes inside the one outlined area. */
    private val ReplaySnapshot.inside: List<ReplayNode> get() = outlines.single().nodes

    /** True when a tap in the middle of [n] would be kept. */
    private fun ReplaySnapshot.keepsTapOn(n: ReplayNode) = ReplayPrivacy.tapAllowed(this, n.x + n.w / 2, n.y + n.h / 2)

    /** The Compose view of the screen. */
    private fun composeView(v: View = activity.window.decorView): View? =
        if (v.javaClass.simpleName == "AndroidComposeView") v
        else (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { composeView(g.getChildAt(it)) } }

    @Test
    fun `words show only on a text marked for it, and never when the site hides text`() {
        val content = @Composable {
            Column {
                Text("Your basket", Modifier.msUnmask())
                Text("Jane Doe")
                Column(Modifier.msUnmask()) { Text("Private message") }
            }
        }
        val texts = read(content = content).inside.filter { it.k == "text" }
        assertEquals(listOf("Your basket", null, null), texts.map { it.tx })
        assertTrue(texts.drop(1).all { it.x % 16 == 0.0 && it.w % 16 == 0.0 })
        assertTrue(again(maskText = true).nodes.all { it.tx == null })
    }

    @Test
    fun `a button marked safe doesn't show the texts merged into it`() {
        val nodes = read { Button({}, Modifier.msUnmask()) { Text("Call Jane") } }.inside
        assertEquals(listOf("box", "text"), nodes.map { it.k })
        assertNull(nodes[1].tx)
    }

    @Test
    fun `a field is one box that looks the same empty and full, whatever is typed, selected or marked`() {
        /** The outline of three fields holding [value]. */
        fun fields(value: TextFieldValue) = read {
            Column(Modifier.msUnmask()) {
                BasicTextField(value, {}, Modifier.size(300.dp, 40.dp).msUnmask())
                OutlinedTextField(value, {}, Modifier.size(300.dp, 60.dp), label = { Text("Card", Modifier.msUnmask()) })
                BasicTextField(value, {}, Modifier.size(300.dp, 40.dp), visualTransformation = PasswordVisualTransformation())
            }
        }.inside
        val full = fields(TextFieldValue("4111 1111", TextRange(2, 5)))
        assertEquals(fields(TextFieldValue("")), full)
        assertEquals(3, full.count { it.k == "input" || it.k == "secure" })
        assertTrue(full.all { it.k in setOf("input", "secure") && it.tx == null })
    }

    @Test
    fun `a private area is one grey box, whatever is in it, and keeps no tap`() {
        val screen = read {
            Column {
                Column(Modifier.msPrivate()) {
                    Text("Diagnosis", Modifier.msUnmask())
                    Button({}) { Text("Yes") }
                }
                Button({}) { Text("Next") }
            }
        }
        assertEquals(listOf("grey", "box", "text"), screen.inside.map { it.k })
        assertFalse(screen.keepsTapOn(screen.inside[0]))
        assertTrue(screen.keepsTapOn(screen.inside[1]))
    }

    @Test
    fun `what the app hides from accessibility is grey, and descriptions are never sent`() {
        val nodes = read {
            Column {
                Box(Modifier.size(100.dp).clearAndSetSemantics { contentDescription = "Balance 1,234" })
                Image(ColorPainter(Color.Red), "Photo of Jane", Modifier.size(50.dp))
                Checkbox(true, {}, Modifier.semantics { contentDescription = "I smoke" })
            }
        }.inside
        assertEquals(listOf("grey", "image", "box"), nodes.map { it.k })
        assertTrue(nodes.all { it.tx == null })
    }

    @Test
    fun `a PIN pad scrolled partly out of view keeps no tap`() {
        val pad = read {
            Column {
                Text("Enter your PIN", Modifier.height(200.dp))
                Column(Modifier.height(250.dp).verticalScroll(ScrollState(25))) {
                    for (row in listOf("123", "456", "789")) {
                        Row { for (key in row) Button({}, Modifier.size(90.dp, 80.dp)) { Text("$key") } }
                    }
                    Row { Button({}, Modifier.offset(90.dp).size(90.dp, 80.dp)) { Text("0") } }
                }
            }
        }
        val keys = pad.inside.filter { it.k == "box" }
        assertEquals(55.0, keys.first().h, 1.0) // 25 of the first row's 80 are out of view
        assertTrue(keys.none { pad.keepsTapOn(it) })
    }

    @Test
    fun `a PIN pad of buttons keeps no tap, and neither does one drawn on a canvas`() {
        val pad = read {
            Column {
                Text("Enter your PIN", Modifier.padding(bottom = 160.dp))
                for (row in listOf("123", "456", "789")) {
                    Row { for (key in row) Button({}, Modifier.size(90.dp, 70.dp)) { Text("$key") } }
                }
                Row { Button({}, Modifier.offset(90.dp).size(90.dp, 70.dp)) { Text("0") } }
            }
        }
        val keys = pad.inside.filter { it.k == "box" }
        assertEquals(10, keys.size)
        assertTrue(ReplayPrivacy.tapAllowed(pad, 5.0, 5.0)) // on the words above it
        assertTrue(keys.none { pad.keepsTapOn(it) })
        assertEquals(1, ReplayPrivacy.hideKeypads(pad.nodes)!!.count { it.k == "grey" })
        val drawn = read { Canvas(Modifier.size(300.dp)) { drawRect(Color.Gray) } }
        assertFalse(ReplayPrivacy.tapAllowed(drawn, 150.0, 150.0))
    }

    @Test
    fun `a pad drawn in something bigger that can be tapped keeps no tap, and neither does a picture of one`() {
        val pad = @Composable { Canvas(Modifier.size(240.dp, 320.dp)) { drawRect(Color.Gray) } }
        val screens = listOf<@Composable () -> Unit>(
            { Box(Modifier.fillMaxSize().clickable {}) { pad() } },
            { Box(Modifier.size(240.dp, 320.dp).clickable {}) { pad() } },
            { Image(ColorPainter(Color.Red), "Keypad", Modifier.size(240.dp, 320.dp)) },
            // On top of words that show.
            {
                Box {
                    Column { repeat(20) { Text("Some words that show") } }
                    Box(Modifier.size(240.dp, 320.dp).clickable {}) { pad() }
                }
            },
            // Scrolled away but for its last row.
            {
                Column(Modifier.height(60.dp).verticalScroll(ScrollState(260))) {
                    Box(Modifier.size(240.dp, 320.dp).clickable {}) { pad() }
                }
            },
        )
        for ((i, content) in screens.withIndex()) {
            val screen = read(content = content)
            for (x in listOf(20.0, 60.0, 120.0)) {
                for (y in listOf(8.0, 30.0, 55.0)) assertFalse("$i $x $y", ReplayPrivacy.tapAllowed(screen, x, y))
            }
        }
    }

    @Test
    fun `keys that are pictures keep no tap`() {
        val screen = read {
            Column { repeat(3) { Row { repeat(3) { Image(ColorPainter(Color.Red), "key", Modifier.padding(8.dp).size(64.dp)) } } } }
        }
        val keys = screen.inside.filter { it.k == "image" }
        assertEquals(9, keys.size)
        assertTrue(keys.none { screen.keepsTapOn(it) })
        assertTrue(screen.nodes.none { it.k == "box" && it.w == 64.0 }) // the boxes that stand for them aren't sent
    }

    @Test
    fun `a View placed in a private area is hidden with it`() {
        /** A card form written with Android Views. */
        val form = @Composable {
            AndroidView({ context ->
                LinearLayout(context).apply {
                    setBackgroundColor(android.graphics.Color.GREEN)
                    addView(TextView(context).apply { text = "Jane Doe"; Analytics.unmask(this) })
                    addView(EditText(context).apply { setText("4111 1111") })
                }
            }, Modifier.size(300.dp, 100.dp))
        }
        val open = read { Column { form(); Text("Next") } }
        assertTrue(open.nodes.any { it.tx == "Jane Doe" } && open.nodes.any { it.k == "input" })
        assertFalse(ReplayPrivacy.tapAllowed(open, 20.0, 10.0)) // Compose doesn't tell what a View is
        for (hidden in listOf(Modifier.msPrivate(), Modifier.clearAndSetSemantics {})) {
            val screen = read { Column { Column(hidden) { form() }; Text("Next") } }
            assertEquals(1, screen.nodes.count { it.k == "grey" })
            assertTrue("${screen.nodes}", screen.nodes.none { it.k == "input" || it.tx != null || it.bg == "#00ff00" })
            assertFalse(ReplayPrivacy.tapAllowed(screen, 50.0, 50.0))
        }
    }

    @Test
    fun `a View in a private area that is scrolled under something stays hidden`() {
        /** A private card form in a list scrolled by [by], under a bar of 60 points and before the text "Next". */
        fun scrolled(by: Int, hidden: Modifier) = read {
            Column(Modifier.fillMaxSize()) {
                Text("Card", Modifier.height(60.dp))
                Column(Modifier.height(300.dp).verticalScroll(ScrollState(by))) {
                    Box(hidden) {
                        AndroidView({ context ->
                            LinearLayout(context).apply {
                                orientation = LinearLayout.VERTICAL
                                setBackgroundColor(android.graphics.Color.GREEN)
                                addView(TextView(context).apply { text = "Jane Doe"; Analytics.unmask(this) })
                                addView(EditText(context).apply { setText("4111 1111") })
                            }
                        }, Modifier.size(300.dp, 100.dp))
                    }
                    Text("Next", Modifier.height(600.dp))
                }
            }
        }
        assertTrue(scrolled(50, Modifier).nodes.any { it.tx == "Jane Doe" }) // a View isn't clipped by Compose
        // Partly and wholly under the bar, and private from the outside in or scaled as well.
        for (by in listOf(0, 50, 95, 110)) {
            for (hidden in listOf(Modifier.msPrivate(), Modifier.clearAndSetSemantics {}, Modifier.scale(0.5f).msPrivate())) {
                val nodes = scrolled(by, hidden).nodes
                assertTrue("$by $nodes", nodes.none { it.k == "input" || it.tx != null || it.bg == "#00ff00" })
                assertEquals("$by $nodes", 2, nodes.count { it.k == "text" })
            }
        }
    }

    @Test
    fun `a private list hides the Views it scrolled out of its own box`() {
        /** A card form of 100 points high written with Android Views. */
        val form = @Composable {
            AndroidView({ context ->
                LinearLayout(context).apply {
                    setBackgroundColor(android.graphics.Color.GREEN)
                    addView(TextView(context).apply { text = "Jane Doe"; Analytics.unmask(this) })
                    addView(EditText(context).apply { setText("4111 1111") })
                }
            }, Modifier.size(300.dp, 100.dp))
        }
        for (hidden in listOf(Modifier.msPrivate(), Modifier.clearAndSetSemantics {})) {
            val screens = listOf<@Composable () -> Unit>(
                // Above the box, below it, in a lazy list, and moved out of it.
                { Column(Modifier.height(300.dp).then(hidden).verticalScroll(ScrollState(110))) { form(); Box(Modifier.height(900.dp)) } },
                { Column(Modifier.height(300.dp).then(hidden).verticalScroll(ScrollState(0))) { Box(Modifier.height(320.dp)); form() } },
                { LazyColumn(Modifier.height(300.dp).then(hidden), LazyListState(0, 60)) { items(9) { form() } } },
                { Box(Modifier.size(300.dp, 100.dp).then(hidden).offset(y = 150.dp)) { form() } },
            )
            for ((i, content) in screens.withIndex()) {
                val screen = read { Column(Modifier.fillMaxSize()) { Text("Card", Modifier.height(150.dp)); content() } }
                val nodes = screen.nodes
                assertTrue("$i $nodes", nodes.none { it.k == "input" || it.tx != null || it.bg == "#00ff00" })
                assertEquals("$i $nodes", 1, nodes.count { it.k == "text" })
                if (i == 3) assertFalse(ReplayPrivacy.tapAllowed(screen, 50.0, 350.0)) // where it was moved to
            }
        }
    }

    @Test
    fun `what is in a private area that was moved out of its box isn't sent, and keeps no tap`() {
        /** A private column of [texts], 40 points high each, moved 200 points down; the same without a size of its own. */
        fun moved(texts: Int, hidden: Modifier) = read {
            Box(Modifier.fillMaxSize()) {
                Column { repeat(20) { Text("Row", Modifier.width(390.dp).height(40.dp)) } }
                Column(hidden.offset(y = 200.dp)) { repeat(texts) { Text("Jane".repeat(it + 1), Modifier.height(40.dp)) } }
            }
        }
        val spill = Modifier.layout { m, c -> val p = m.measure(c); layout(0, 0) { p.place(0, 0) } }
        for (hidden in listOf(Modifier.size(300.dp, 100.dp).msPrivate(), Modifier.msPrivate().then(spill))) {
            val one = moved(1, hidden)
            val four = moved(4, hidden)
            assertEquals(one.nodes, four.nodes)
            assertTrue("${four.nodes}", four.nodes.count { it.k == "grey" } <= 1)
            for (y in listOf(210.0, 290.0)) assertFalse("$y ${four.unseen}", ReplayPrivacy.tapAllowed(four, 2.0, y))
            assertTrue(ReplayPrivacy.tapAllowed(four, 10.0, 500.0))
        }
    }

    @Test
    fun `nothing of a private View is sent, also not what sticks out of it or is in a field`() {
        /** A View of 100 points high whose child, a video or camera view, sticks out of it at the bottom. */
        val web = @Composable {
            AndroidView({ context ->
                FrameLayout(context).apply {
                    clipChildren = false
                    addView(SurfaceView(context), FrameLayout.LayoutParams(200, 80).apply { topMargin = 150 })
                    addView(TextView(context).apply { text = "Jane Doe"; Analytics.unmask(this) })
                }
            }, Modifier.size(300.dp, 100.dp))
        }
        read { Column { web() } }.nodes.let { n -> assertTrue("$n", n.any { it.k == "grey" }) }
        val screens = listOf<@Composable () -> Unit>(
            { Column { Column(Modifier.msPrivate()) { web() }; Text("Next") } },
            { Column(Modifier.height(300.dp).msPrivate().verticalScroll(ScrollState(0))) { Box(Modifier.height(320.dp)); web() } },
        )
        for ((i, content) in screens.withIndex()) {
            val nodes = read(content = content).nodes
            assertEquals("$i $nodes", 1, nodes.count { it.k == "grey" })
            assertTrue("$i $nodes", nodes.none { it.tx != null })
        }
        val field = read {
            BasicTextField("", {}, Modifier.size(300.dp, 100.dp), decorationBox = { inner ->
                Box(Modifier.msPrivate()) { web() }
                inner()
            })
        }.nodes
        assertTrue("$field", field.none { it.k == "grey" || it.tx != null })
        assertEquals("$field", 1, field.count { it.k == "input" })
    }

    @Test
    fun `a tap on what sticks out of a private View is dropped`() {
        val panel = @Composable { hidden: Modifier ->
            Box(Modifier.fillMaxSize()) {
                Column { repeat(20) { Text("Row", Modifier.width(390.dp).height(40.dp)) } }
                Box(hidden) {
                    AndroidView({ context ->
                        FrameLayout(context).apply {
                            clipChildren = false
                            addView(SurfaceView(context), FrameLayout.LayoutParams(200, 80).apply { topMargin = 150 })
                        }
                    }, Modifier.size(300.dp, 100.dp))
                }
            }
        }
        val screen = read { panel(Modifier.msPrivate()) }
        assertFalse(ReplayPrivacy.tapAllowed(screen, 5.0, 190.0))
        assertTrue("on the row beside it", ReplayPrivacy.tapAllowed(screen, 2.0, 300.0))
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-420dpi")
    fun `a View right below a private place stays, also where a point isn't a whole number of pixels`() {
        for (height in 20..60) {
            val nodes = read {
                Column(Modifier.padding(top = 11.dp)) {
                    Box(Modifier.size(200.dp, height.dp).msPrivate())
                    AndroidView({ TextView(it).apply { text = "Next" } }, Modifier.size(200.dp, 40.dp))
                }
            }.nodes
            assertEquals("$height $nodes", 1, nodes.count { it.k == "text" })
        }
    }

    @Test
    fun `an area is grey when its private places are too many or take too long`() {
        /** A private column moved out of its box, with [count] texts in it. */
        fun places(count: Int) {
            read { Column(Modifier.size(10.dp).msPrivate().offset(y = 20.dp)) { repeat(count) { Text("a", Modifier.requiredHeight(1.dp)) } } }
        }
        val room = 5000
        places(200)
        assertNotNull(ComposeOutline.read(composeView()!!, 0f, 0f, 1f, true, room))
        var now = 0L
        ComposeOutline.clock = { now += 100_000; now } // the 8 ms are used up inside the private place
        assertNull(ComposeOutline.read(composeView()!!, 0f, 0f, 1f, true, room))
        ComposeOutline.clock = { 0L }
        places(400)
        assertNull(ComposeOutline.read(composeView()!!, 0f, 0f, 1f, true, room))
        read { Box(Modifier.size(390.dp, 800.dp).msPrivate()) { repeat(2100) { Text("a") } } } // all inside it
        assertNull(ComposeOutline.read(composeView()!!, 0f, 0f, 1f, true, room))
    }

    @Test
    fun `keys that Compose only has a description of keep no tap`() {
        /** A drawn key that takes touches itself; [mark] is all Compose knows of it. */
        val key = @Composable { mark: Modifier -> Canvas(mark.size(64.dp).pointerInput(Unit) {}) { drawRect(Color.Gray) } }
        for (mark in listOf(Modifier.semantics { contentDescription = "1" }, Modifier.testTag("key"))) {
            val pad = read { Column { repeat(3) { Row { repeat(3) { key(mark) } } } } }
            assertEquals(1, ReplayPrivacy.hideKeypads(pad.nodes + pad.unseen)!!.count { it.k == "grey" })
            for (x in listOf(32.0, 96.0, 160.0)) assertFalse(ReplayPrivacy.tapAllowed(pad, x, 32.0))
            assertFalse(ReplayPrivacy.tapAllowed(read { Column { key(mark) } }, 32.0, 32.0)) // one by itself neither
        }
        // Also with a digit in each: the text is known, what is around it isn't.
        val texts = read {
            Column { repeat(3) { Row { repeat(3) { Box(Modifier.testTag("key").size(64.dp)) { Text("1") } } } } }
        }
        assertTrue(texts.inside.none { texts.keepsTapOn(it) })
    }

    @Test
    fun `a pad beside a field, or a tall picture behind a text, keeps no tap`() {
        val beside = read {
            Row {
                BasicTextField("", {}, Modifier.size(100.dp, 40.dp))
                Canvas(Modifier.size(240.dp, 40.dp)) { drawRect(Color.Gray) }
            }
        }
        assertTrue(ReplayPrivacy.tapAllowed(beside, 50.0, 20.0))
        assertFalse(ReplayPrivacy.tapAllowed(beside, 200.0, 20.0))
        val picture = read {
            Box {
                Image(ColorPainter(Color.Red), "Keypad", Modifier.size(240.dp, 320.dp))
                Text("1 2 3", Modifier.size(200.dp, 40.dp))
            }
        }
        assertFalse(ReplayPrivacy.tapAllowed(picture, 50.0, 20.0))
    }

    @Test
    fun `texts that can be tapped and Views don't give their width away`() {
        val nodes = read {
            Column(Modifier.fillMaxSize()) {
                Text("$1,234.56", Modifier.clickable {})
                Text("$1,234.56", Modifier.msPrivate())
                AndroidView({ TextView(it).apply { text = "$1,234.56"; textSize = 21f } })
            }
        }.nodes
        assertEquals("$nodes", listOf(2, 1), listOf("text", "grey").map { k -> nodes.count { it.k == k } })
        for (n in nodes.filter { it.w < 390 }) {
            assertEquals("$n", 0.0, n.x % 16, 0.0)
            assertEquals("$n", 0.0, (n.x + n.w) % 16, 0.0)
        }
        // An area no wider than its text doesn't tell either.
        read { Text("One") }
        activity.setContentView(ComposeView(activity).apply { setContent { Text("$1,234.56") } }, LayoutParams(-2, -2))
        val small = again()
        assertEquals(0.0, small.nodes.last().w % 16, 0.0)
        assertTrue("${small.nodes}", small.nodes.filter { it.w % 16 != 0.0 }.all { it.w == 390.0 })
    }

    @Test
    fun `all the Compose areas of a screen share one time limit`() {
        read { Text("One") }
        var now = 0L
        // Every look at the clock takes 1 ms, so one area is done in time and the rest aren't.
        ComposeOutline.clock = { now += 1_000_000; now }
        activity.setContentView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            repeat(5) { addView(ComposeView(activity).apply { setContent { Text("Area") } }) }
        })
        val screen = again()
        assertTrue("${screen.outlines.size}", screen.outlines.size in 1..3)
        assertEquals(5 - screen.outlines.size, screen.nodes.count { it.k == "grey" })
    }

    @Test
    fun `a field that grows with what is typed, or has the focus, looks the same`() {
        /** The outline of a field as wide as [value], which may have the focus. */
        fun field(value: String, width: Int, focused: Boolean): List<ReplayNode> {
            val focus = FocusRequester()
            read {
                Column(Modifier.fillMaxSize()) {
                    BasicTextField(value, {}, Modifier.width(width.dp).focusRequester(focus))
                }
            }
            if (focused) focus.requestFocus()
            return again().inside
        }
        val empty = field("", 8, false)
        assertEquals(listOf("input"), empty.map { it.k })
        assertEquals(empty, field("1234567", 90, false))
        assertEquals(empty, field("1234567", 90, true))
    }

    @Test
    fun `a camera or video view placed in Compose is grey on top of the outline`() {
        val screen = read { Box(Modifier.fillMaxSize()) { AndroidView({ SurfaceView(it) }, Modifier.size(200.dp)) } }
        val last = screen.nodes.last()
        assertEquals("grey", last.k)
        assertFalse(screen.keepsTapOn(last))
    }

    @Test
    fun `places are the screen's, also with large text and right to left`() {
        val screen = read {
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl, LocalDensity provides Density(1f, fontScale = 2f),
            ) { Column(Modifier.fillMaxSize()) { BasicText("Hello", Modifier.msUnmask()) } }
        }
        val at = IntArray(2).also(composeView()!!::getLocationOnScreen)
        val text = screen.inside.single()
        assertEquals(390.0, text.x + text.w, 1.0)
        assertEquals(at[1].toDouble(), text.y, 1.0)
    }

    @Test
    fun `only rows on the screen are in the outline`() {
        val nodes = read { LazyColumn(Modifier.height(400.dp)) { items(1000) { Text("Row $it", Modifier.height(50.dp)) } } }.inside
        assertTrue("${nodes.size}", nodes.count { it.k == "text" } in 8..9)
    }

    @Test
    fun `the area stays one grey box when outlines are off, too big or too slow`() {
        val screen = read(outlines = false) { Text("Hello") }
        assertTrue(screen.outlines.isEmpty())
        assertEquals("grey", screen.nodes.last().k)
        val view = composeView()!!
        assertNotNull(ComposeOutline.read(view, 0f, 0f, 1f, true, room = 1))
        assertNull(ComposeOutline.read(view, 0f, 0f, 1f, true, room = 400, nanos = -1)) // the capture's time was used up
        assertNull(ComposeOutline.read(view, 0f, 0f, 1f, true, room = 0))
        var now = 0L
        assertNull(ComposeOutline.read(View(activity), 0f, 0f, 1f, true, room = 400))
        ComposeOutline.clock = { now += 10_000_000; now }
        assertNull(ComposeOutline.read(view, 0f, 0f, 1f, true, room = 400))
    }
}
