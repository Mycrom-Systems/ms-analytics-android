// Tests for the screen walk (ReplayCapture.kt) on real Android Views, run on the JVM with Robolectric: what a private
// area, a PIN pad and typed text become, and which taps on them would be recorded.
package com.metricsensei.analytics

import android.app.Activity
import android.graphics.drawable.BitmapDrawable
import android.graphics.Bitmap
import android.content.Context
import android.graphics.Color
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
class ReplayCaptureTest {
    private lateinit var activity: Activity
    /** The view everything is added to; it lets children stick out of their parents. */
    private lateinit var root: FrameLayout

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().windowFocusChanged(true).get()
        root = FrameLayout(activity).apply { clipChildren = false }
        activity.setContentView(root)
    }

    /** Puts [view] at ([x], [y]) with size [w] x [h] in [parent]. */
    private fun <V : View> place(view: V, x: Int, y: Int, w: Int, h: Int, parent: ViewGroup = root): V {
        parent.addView(view, FrameLayout.LayoutParams(w, h).apply { leftMargin = x; topMargin = y })
        return view
    }

    /** What the screen shows, laid out first. */
    private fun read(): ReplaySnapshot {
        ShadowLooper.idleMainLooper()
        return ReplayCapture.capture(activity, maskText = false, outlines = true)!!
    }

    /** The top of [root] in the window (below the title bar), in points. */
    private val top: Double get() = IntArray(2).also(root::getLocationInWindow)[1].toDouble()

    /** True when a tap at ([x], [y]) inside [root] would be recorded. */
    private fun tapKept(x: Double, y: Double): Boolean {
        return ReplayPrivacy.tapAllowed(read(), x, top + y)
    }

    @Test
    fun `a private view is one grey box covering what sticks out of it, even when unmasked`() {
        val area = place(FrameLayout(activity), 20, 100, 100, 50)
        place(TextView(activity).apply { text = "Diagnosis" }, 0, 0, 100, 20, area)
        val out = place(View(activity).apply { setBackgroundColor(Color.BLUE) }, 0, 0, 80, 40, area)
        out.translationX = 70f
        out.translationY = 40f
        Analytics.unmask(area)
        assertTrue(read().nodes.any { it.tx == "Diagnosis" })
        Analytics.markPrivate(area)
        val nodes = read().nodes
        assertTrue(nodes.none { it.y >= top && (it.k == "text" || it.bg == "#0000ff") }) // above it is the title bar
        val grey = nodes.single { it.k == "grey" }
        assertEquals(listOf(20.0, top + 100, 150.0, 80.0), listOf(grey.x, grey.y, grey.w, grey.h))
        assertFalse(tapKept(160.0, 170.0))
        assertTrue(tapKept(300.0, 170.0))
    }

    @Test
    fun `a private area that scrolls covers only what shows`() {
        val scroll = place(ScrollView(activity).apply { tag = "ms-private" }, 0, 0, 390, 200)
        scroll.addView(TextView(activity).apply { height = 3000 })
        assertEquals(200.0, read().nodes.single { it.k == "grey" }.h, 0.0)
        assertTrue(tapKept(100.0, 300.0))
    }

    @Test
    fun `a transparent private view still keeps its taps out`() {
        Analytics.markPrivate(place(Button(activity).apply { alpha = 0f }, 0, 0, 100, 100))
        assertFalse(tapKept(50.0, 50.0))
    }

    @Test
    fun `a PIN pad of buttons is hidden with its zero, and the rest of the screen stays`() {
        for (i in 0 until 10) {
            val column = if (i == 9) 1 else i % 3
            place(Button(activity).apply { text = "${(i + 1) % 10}" }, 45 + column * 110, 300 + i / 3 * 90, 80, 80)
        }
        place(TextView(activity).apply { text = "Enter your PIN" }, 100, 100, 200, 30)
        assertFalse(tapKept(85.0, 340.0))
        assertFalse(tapKept(195.0, 610.0))
        assertTrue(tapKept(200.0, 110.0))
    }

    @Test
    fun `taps and places are the window's, wherever the window is on the screen`() {
        Analytics.markPrivate(place(View(activity), 0, 600, 390, 100))
        val before = read().nodes.map { it.k to it.y }
        // The lower half of a split screen: the window starts further down the screen.
        val info = activity.window.decorView.rootView
        ReflectionHelpers.setField(ReflectionHelpers.getField<Any>(info, "mAttachInfo"), "mWindowTop", 422)
        assertEquals(422, IntArray(2).also(info::getLocationOnScreen)[1])
        assertEquals(before, read().nodes.map { it.k to it.y })
        assertFalse(tapKept(100.0, 650.0))
        var seen: Pair<Double, Double>? = null
        val observer = ReplayTapObserver(activity.window.callback, 1f) { x, y -> seen = x to y }
        val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 100f, 650f + 422f, 0) // on the screen
        down.offsetLocation(0f, -422f) // as Android hands it to the window
        observer.dispatchTouchEvent(down)
        assertEquals(100.0 to 650.0, seen)
    }

    @Test
    fun `a scaled, turned or moved view is where it shows`() {
        val scaled = place(FrameLayout(activity).apply { scaleX = 2f; scaleY = 2f }, 100, 100, 100, 100)
        Analytics.markPrivate(place(View(activity), 50, 50, 50, 50, scaled))
        val grey = read().nodes.single { it.k == "grey" }
        // Scaling grows a view around its middle (150, 150): its right lower quarter is now 150 to 250.
        assertEquals(listOf(150.0, top + 150, 100.0, 100.0), listOf(grey.x, grey.y, grey.w, grey.h))
        assertFalse(tapKept(240.0, 240.0))
        assertTrue(tapKept(60.0, 60.0))
    }

    @Test
    fun `a private view or a PIN pad in a transparent parent still keeps its taps out, and nothing of it is sent`() {
        val clear = place(FrameLayout(activity).apply { alpha = 0f }, 0, 0, 390, 600)
        for (i in 0 until 9) {
            place(Button(activity).apply { text = "${i + 1}" }, 45 + i % 3 * 110, 20 + i / 3 * 90, 80, 80, clear)
        }
        Analytics.markPrivate(place(View(activity), 0, 500, 100, 100, clear))
        assertFalse(tapKept(85.0, 60.0))
        assertFalse(tapKept(50.0, 550.0))
        assertTrue(read().nodes.none { it.y >= top && it.k == "text" })
    }

    @Test
    fun `a private view that sticks out of a parent without a size is seen`() {
        val empty = place(FrameLayout(activity).apply { clipChildren = false }, 0, 0, 0, 0)
        val inside = View(activity).apply { layoutParams = FrameLayout.LayoutParams(100, 100) }
        Analytics.markPrivate(inside)
        empty.addView(inside)
        read()
        inside.layout(0, 0, 100, 100)
        assertTrue(ReplayCapture.capture(activity, maskText = false, outlines = true)!!.nodes.any { it.k == "grey" })
    }

    @Test
    fun `a pad the app draws itself on one view keeps no tap`() {
        place(object : View(activity) {}, 0, 0, 300, 300)
        assertFalse(tapKept(150.0, 150.0))
        assertTrue(read().nodes.none { it.k == "grey" })
        assertTrue(tapKept(150.0, 400.0))
    }

    /** One key of a pad that the app draws itself, all of it. */
    private class DrawnKey(context: Context) : View(context)

    /** Puts ten keys of 80 x 80 made by [key] in [parent], as on a phone's PIN pad. */
    private fun placePad(parent: ViewGroup = root, key: () -> View) {
        for (i in 0 until 10) {
            place(key(), 45 + (if (i == 9) 1 else i % 3) * 110, 300 + i / 3 * 90, 80, 80, parent)
        }
    }

    @Test
    fun `a pad of keys the app draws one by one keeps no tap`() {
        placePad { DrawnKey(activity) }
        val screen = read()
        assertTrue(screen.nodes.none { it.y >= top }) // nothing of it is sent
        for (i in 0 until 10) assertFalse("$i", tapKept(85.0 + (if (i == 9) 1 else i % 3) * 110, 340.0 + i / 3 * 90))
        assertTrue(tapKept(200.0, 100.0))
    }

    @Test
    fun `a pad of keys with a drawing for a background keeps no tap`() {
        val picture = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        placePad { View(activity).apply { background = BitmapDrawable(resources, picture) } }
        assertFalse(tapKept(85.0, 340.0))
        assertTrue(tapKept(200.0, 100.0))
    }

    /** What an app's own copy of Android's keypad view is called. */
    private class KeyboardView(context: Context) : FrameLayout(context)

    @Test
    fun `Android's keypad view and copies of it are grey`() {
        place(KeyboardView(activity), 0, 500, 390, 80)
        assertFalse(tapKept(100.0, 540.0))
        @Suppress("DEPRECATION")
        val keypad = place(android.inputmethodservice.KeyboardView(activity, null), 0, 300, 390, 80)
        read()
        keypad.layout(0, 300, 390, 380) // without keys it asks for no size
        assertFalse(tapKept(100.0, 340.0))
        assertTrue(tapKept(100.0, 450.0))
    }

    /** What a Compose area looks like when an app that shrinks its code renamed its class after all. */
    private class a(context: Context) : ViewGroup(context) {
        init { setWillNotDraw(false) }
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = Unit
    }

    @Test
    fun `a Compose area whose class was renamed keeps no tap`() {
        place(a(activity), 0, 100, 390, 400)
        assertFalse(tapKept(195.0, 300.0))
        assertTrue(tapKept(195.0, 550.0))
    }

    @Test
    fun `a pad under too many transparent labels keeps no tap`() {
        val clear = place(FrameLayout(activity).apply { alpha = 0f }, 0, 0, 390, 800)
        repeat(ReplayCapture.MAX_NODES) { place(TextView(activity), it % 300, 0, 10, 10, clear) }
        place(object : View(activity) {}, 0, 300, 390, 400)
        assertFalse(read().whole)
        assertFalse(tapKept(195.0, 400.0))
    }

    @Test
    fun `a list with too many views outside the window keeps no tap`() {
        val list = place(FrameLayout(activity).apply { clipChildren = false }, 0, 0, 390, 100)
        repeat(3000) { place(FrameLayout(activity).apply { clipChildren = false }, 0, 5000, 10, 10, list) }
        assertFalse(read().whole)
    }

    @Test
    fun `a private view and a PIN pad that are turned keep their taps out`() {
        val turned = place(FrameLayout(activity).apply { rotation = 90f }, 0, 0, 390, 390)
        Analytics.markPrivate(place(View(activity), 0, 0, 100, 50, turned)) // now at the right, 340 to 390
        val grey = read().nodes.single { it.k == "grey" }
        assertEquals(listOf(340.0, top, 50.0, 100.0), listOf(grey.x, grey.y, grey.w, grey.h))
        assertFalse(tapKept(360.0, 80.0))
        assertTrue(tapKept(50.0, 25.0))
        turned.removeAllViews()
        for (i in 0 until 9) place(Button(activity), 20 + i % 3 * 110, 20 + i / 3 * 110, 80, 80, turned)
        assertFalse(tapKept(330.0, 60.0))
    }

    @Test
    fun `private wins over unmask on any level`() {
        val outer = place(FrameLayout(activity), 0, 0, 300, 300)
        val inner = place(FrameLayout(activity), 0, 0, 300, 100, outer)
        place(TextView(activity).apply { text = "Diagnosis" }, 0, 0, 300, 50, inner)
        Analytics.unmask(outer)
        Analytics.markPrivate(inner)
        assertTrue(read().nodes.none { it.tx != null && it.y >= top })
        outer.removeView(inner)
        val asked = place(FrameLayout(activity), 0, 0, 300, 100, outer)
        place(TextView(activity).apply { text = "Diagnosis" }, 0, 0, 300, 50, asked)
        Analytics.markPrivate(outer)
        Analytics.unmask(asked)
        assertTrue(read().nodes.none { it.tx != null && it.y >= top })
    }

    @Test
    fun `a screen with too much on it is one grey box`() {
        repeat(ReplayCapture.MAX_NODES) { place(TextView(activity), it % 300, it, 10, 10) }
        val screen = read()
        assertFalse(screen.whole)
        assertEquals(listOf("grey"), screen.nodes.map { it.k })
    }

    @Test
    fun `typed text is never read, whatever the marker`() {
        val field = place(EditText(activity).apply { setText("4111 1111"); hint = "Card number" }, 20, 100, 300, 40)
        Analytics.unmask(field)
        val node = read().nodes.single { it.k == "input" }
        assertNull(node.tx)
        assertTrue(read().nodes.all { it.tx == null })
    }

    @Test
    fun `every view known by its class name keeps that name in apps that shrink their code`() {
        val rules = java.io.File("consumer-rules.pro").readText()
        // VideoView and GLSurfaceView are Android's own classes, which are never renamed.
        for (name in ReplayCapture.GREY_NAMES - setOf("VideoView", "GLSurfaceView")) {
            assertTrue(name, Regex("-keepnames class \\S*\\.$name\\s").containsMatchIn(rules))
        }
    }

    @Test
    fun `a screen with too many views is grey and keeps no tap`() {
        repeat(ReplayCapture.MAX_VISITS) { place(View(activity), 0, 0, 1, 1) }
        val screen = read()
        assertFalse(screen.whole)
        assertEquals("grey", screen.nodes.last().k)
    }
}
