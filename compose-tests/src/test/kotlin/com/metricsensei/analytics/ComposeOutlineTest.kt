// What Jetpack Compose screens become in session replay, on real Compose: which words may leave the phone, that typed
// text never shows in any way, and which taps are kept.
package com.metricsensei.analytics

import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.Button
import androidx.compose.material.Checkbox
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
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
        for (hidden in listOf(Modifier.msPrivate(), Modifier.clearAndSetSemantics {})) {
            val screen = read { Column { Column(hidden) { form() }; Text("Next") } }
            assertEquals(1, screen.nodes.count { it.k == "grey" })
            assertTrue("${screen.nodes}", screen.nodes.none { it.k == "input" || it.tx != null || it.bg == "#00ff00" })
            assertFalse(ReplayPrivacy.tapAllowed(screen, 50.0, 50.0))
        }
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
