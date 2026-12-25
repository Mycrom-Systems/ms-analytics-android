// The Android side of session replay: turning the current activity's View tree into a wireframe (wire contract
// wv 1), a flat list of boxes, back to front, in absolute screen points (dp), and noticing taps. Ported from the
// React Native SDK's MsReplayCaptureModule.kt so both record plain Android Views alike. The screen is masked here,
// before anything leaves the main thread:
//   - EditText (any editable field) is an "input" box with no text; a password field is a "secure" box. Neither can
//     ever be unmasked.
//   - TextView text is kept only when the view or an ancestor carries the unmask marker (the tag key
//     R.id.ms_unmask, set by Analytics.unmask(view), or a view tag string starting "ms-unmask"); otherwise the label
//     is a "text" box with no text. The site's maskText setting removes even that text again (Replay.kt).
//   - A view with the private marker (the tag key R.id.ms_private, set by Analytics.markPrivate(view), or a view tag
//     string starting "ms-private") is one "grey" box covering everything in it. Nothing inside is read, and it wins
//     over the unmask marker.
//   - WebView, SurfaceView, TextureView, VideoView, map views and camera previews are "grey" boxes.
//   - Jetpack Compose: an AndroidComposeView draws everything itself, so it is one opaque view to this walk and one
//     "grey" box. When the site turned on outlines for the app, ComposeOutline.kt reads what is in it instead, and
//     Views placed inside Compose (AndroidView) are drawn on top; anything it can't read whole stays grey.
//   - ImageView is an "image" box (never its pixels); a view with a background colour is a "box".
//   - Hidden, zero-size and off-screen views are skipped, and so are transparent ones, but those still take touches: what
//     is in them, and any big view that draws itself in a way that can't be told, counts when a tap is judged.
//   - A screen with too much on it is one grey box. The on-screen
//     keyboard, when shown, is a grey box at the bottom.
//   - At most 400 nodes, 200 characters of text, and the walk stops after looking at 5,000 views; the
//     whole screen is then one "grey" box on top, because what wasn't looked at may be private.
// The replay controller (Replay.kt) decides when to call this (at most once a second, only with consent, the
// site's setting on and the session sampled) and checks the result again before anything is sent.
package com.metricsensei.analytics

import android.app.Activity
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.webkit.WebView
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import java.util.Locale

/**
 * Walks a View tree into wireframe nodes. Only plain Android classes are read. Everything runs on the main thread,
 * so it is kept cheap: one pass, positions added up from the parent's instead of asked per view.
 */
internal object ReplayCapture {
    /** The most nodes per frame (contract). */
    const val MAX_NODES = 400
    /** The longest text sent (contract). */
    const val MAX_TEXT = 200
    /** The view tag string (or its start) that unmasks a view's text and its descendants'. */
    const val UNMASK = "ms-unmask"
    /** The view tag string (or its start) that makes a view and everything in it private: one grey box. */
    const val PRIVATE = "ms-private"
    /** The class Jetpack Compose draws in; its name is kept by consumer-rules.pro. */
    private const val COMPOSE_VIEW = "androidx.compose.ui.platform.AndroidComposeView"
    /** The most views looked at per capture, so a huge tree can't hold the main thread. */
    const val MAX_VISITS = 5000
    /** The most views looked at outside the window (a long list that isn't clipped). */
    private const val MAX_OUTSIDE = 3000
    /** A View beside a private place touches it by less than this, in points, when pixels are turned into points. */
    private const val SLACK = 0.01
    /** A view that draws itself and is bigger than this both ways, in points, could hold a keypad. */
    private const val CANVAS = 100f
    /** Packages whose views show everything they are through their type: never an unknown drawing. */
    private val KNOWN_PACKAGES = listOf("android.", "androidx.", "com.google.android.material.", "com.facebook.react.")

    /**
     * Simple class names (of a view or any superclass) that are never readable: shown as grey boxes. Matched by
     * name so the SDK needs none of these libraries (maps, players, CameraX, ads, Jetpack Compose). Each name is also in
     * consumer-rules.pro, or an app that shrinks its code would rename the class and this list would miss it.
     */
    val GREY_NAMES = setOf(
        "MapView", "GoogleMap", "PlayerView", "StyledPlayerView", "VideoView", "CameraView", "PreviewView",
        "GLSurfaceView", "AdView", "NativeAdView", "AndroidComposeView", "KeyboardView",
    )

    /** Per view class: true when the class (or a superclass) is in [GREY_NAMES]. Touched on the main thread only. */
    private val greyCache = HashMap<Class<*>, Boolean>()

    /** The state of one walk of a window of [width] x [height] pixels: the nodes so far and the views looked at. */
    private class Walk(val density: Float, val width: Int, val height: Int, val maskText: Boolean, val outlines: Boolean) {
        val nodes = ArrayList<ReplayNode>()
        /** The Compose areas shown as outlines instead of one grey box. */
        val areas = ArrayList<ReplayOutline>()
        /** What isn't drawn but still takes touches; only used to judge taps. */
        val unseen = ArrayList<ReplayNode>()
        /** The nanoseconds this capture's outlines may still take. */
        var outlineLeft = ComposeOutline.MAX_NANOS
        var visits = 0
        /** Views looked at outside the window. */
        var outside = 0

        /** True once a limit stopped the walk. */
        val full: Boolean
            get() = nodes.size >= MAX_NODES || unseen.size >= MAX_NODES || visits >= MAX_VISITS || outside >= MAX_OUTSIDE
    }

    /**
     * Where a view puts its children, in the window's pixels: at an offset, or by a matrix once a view above is scaled,
     * turned or moved by an animation.
     */
    private class Place(val x: Float, val y: Float, val matrix: Matrix?) {
        /** The box of [view], a child of this place. */
        fun boxOf(view: View): RectF {
            val box = RectF(0f, 0f, view.width.toFloat(), view.height.toFloat())
            if (!view.matrix.isIdentity) view.matrix.mapRect(box)
            box.offset(view.left.toFloat(), view.top.toFloat())
            if (matrix != null) matrix.mapRect(box) else box.offset(x, y)
            return box
        }

        /** Where [view], a child of this place, puts its own children. */
        fun inside(view: View): Place {
            if (matrix == null && view.matrix.isIdentity) {
                return Place(x + view.left - view.scrollX, y + view.top - view.scrollY, null)
            }
            val m = if (matrix != null) Matrix(matrix) else Matrix().apply { setTranslate(x, y) }
            m.preTranslate(view.left.toFloat(), view.top.toFloat())
            m.preConcat(view.matrix)
            m.preTranslate(-view.scrollX.toFloat(), -view.scrollY.toFloat())
            return Place(0f, 0f, m)
        }
    }

    /**
     * The wireframe of [activity]'s window, or null when the window has no focus (a dialog, a system sheet or
     * another app is in front: dialogs are separate windows and may hold anything, so nothing is captured).
     * Everything is in the window's own coordinates, as touches are, so it also holds in split screen.
     * [maskText] true means no text is read at all; [outlines] true shows Compose areas as outlines
     * (ComposeOutline.kt) instead of one grey box. Must run on the main thread.
     */
    fun capture(activity: Activity, maskText: Boolean, outlines: Boolean): ReplaySnapshot? {
        val window = activity.window ?: return null
        val root = window.decorView
        if (!root.hasWindowFocus() || root.width == 0 || root.height == 0) return null
        val density = activity.resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
        val walk = Walk(density, root.width, root.height, maskText, outlines)
        visit(walk, root, Place(-root.left.toFloat(), -root.top.toFloat(), null), false, false)
        val whole = !walk.full
        if (!whole) {
            // What wasn't looked at may be private, and half a keypad can't be recognised.
            walk.nodes.clear()
            add(walk, "grey", RectF(0f, 0f, walk.width.toFloat(), walk.height.toFloat()))
        }
        addKeyboard(walk, root)
        return ReplaySnapshot(
            walk.nodes, (walk.width / density).toDouble(), (walk.height / density).toDouble(), whole, walk.areas,
            walk.unseen,
        )
    }

    /**
     * Adds [view] (and, unless it is a leaf kind, its children), a child of [at]. [hidden] is true inside a transparent
     * view: nothing there is drawn, but it takes touches.
     */
    private fun visit(walk: Walk, view: View, at: Place, unmaskedAbove: Boolean, hidden: Boolean) {
        if (walk.full) return
        walk.visits += 1
        if (view.visibility != View.VISIBLE) return
        if (isPrivate(view)) {
            // Also when it is transparent or has no size of its own: it still takes touches, or its children show.
            val area = areaCovered(walk, view, at)
            if (shows(walk, area)) add(walk, "grey", area)
            return
        }
        val box = at.boxOf(view)
        val unmasked = unmaskedAbove || hasUnmaskMarker(view)
        val unseen = hidden || view.alpha <= 0f
        if (view.width <= 0 || view.height <= 0 || !shows(walk, box)) {
            // Its children may stick out of it, and into the window.
            if (view is ViewGroup && !view.clipChildren && !isGrey(view)) {
                walk.visits -= 1
                walk.outside += 1
                visitChildren(walk, view, at, unmasked, unseen)
            }
            return
        }
        when {
            walk.outlines && !unseen && isCompose(view) && outline(walk, view, box) -> {
                if (view is ViewGroup) visitPlaced(walk, view, at, unmasked, walk.areas.last())
                return
            }
            isGrey(view) -> {
                add(walk, "grey", box, unseen = unseen)
                return
            }
            view is EditText -> {
                // Anything typed is never sent, whatever the marker says.
                val kind = if (isPassword(view)) "secure" else "input"
                add(walk, kind, box, bg = colourOf(view.background), unseen = unseen)
                return
            }
            view is TextView -> {
                val text = if (unmasked && !walk.maskText) view.text?.toString()?.take(MAX_TEXT)?.takeIf { it.isNotBlank() } else null
                add(
                    walk, "text", box,
                    bg = colourOf(view.background),
                    fg = hex(view.currentTextColor),
                    fs = (view.textSize / walk.density).toDouble(),
                    tx = text,
                    unseen = unseen,
                )
                return
            }
            view is ImageView -> {
                add(walk, "image", box, unseen = unseen)
                return
            }
            else -> {
                val bg = colourOf(view.background)
                if (bg != null) {
                    add(walk, "box", box, bg = bg, r = radiusOf(view.background, walk.density), unseen = unseen)
                }
                if (drawsItself(view) && box.width() > CANVAS * walk.density && box.height() > CANVAS * walk.density) {
                    add(walk, "grey", box, unseen = true)
                } else if (bg == null && (drawsItself(view) || (isLeaf(view) && view.background != null))) {
                    // Something is drawn here that has no colour to send. It could be one key of a keypad.
                    add(walk, "box", box, unseen = true)
                }
            }
        }
        if (view is ViewGroup) visitChildren(walk, view, at, unmasked, unseen)
    }

    /** Visits the children of [group], itself a child of [at]. */
    private fun visitChildren(walk: Walk, group: ViewGroup, at: Place, unmasked: Boolean, hidden: Boolean) {
        val inside = at.inside(group)
        for (i in 0 until group.childCount) visit(walk, group.getChildAt(i), inside, unmasked, hidden)
    }

    /** True when some of [box] is in the window. */
    private fun shows(walk: Walk, box: RectF): Boolean =
        box.right > 0 && box.bottom > 0 && box.left < walk.width && box.top < walk.height

    /**
     * True for the app's own view that draws itself and has nothing in it: what it shows can't be told, and it could be a
     * keypad. Also what a Compose area looks like when its class was renamed after all.
     */
    private fun drawsItself(view: View): Boolean =
        !view.willNotDraw() && isLeaf(view) && KNOWN_PACKAGES.none { view.javaClass.name.startsWith(it) }

    /** True when [view] has nothing in it. */
    private fun isLeaf(view: View): Boolean = view !is ViewGroup || view.childCount == 0

    /**
     * Adds the outline of the Compose view [view] on a white background. False, with nothing added, when it can't be
     * read whole: the area is then one grey box.
     */
    private fun outline(walk: Walk, view: View, box: RectF): Boolean {
        val room = MAX_NODES - walk.nodes.size - 1
        val began = ComposeOutline.clock()
        val read = ComposeOutline.read(
            view, box.left, box.top, walk.density, !walk.maskText, room, walk.outlineLeft,
        )
        walk.outlineLeft -= ComposeOutline.clock() - began
        if (read == null) return false
        add(walk, "box", box, bg = "#ffffff")
        val area = walk.nodes.removeAt(walk.nodes.lastIndex)
        walk.nodes.add(ComposeOutline.onGrid(area, (walk.width / walk.density).toDouble())) // it may be as wide as its text
        walk.areas.add(ReplayOutline(area, read.nodes, read.judged, read.secret))
        walk.nodes.addAll(read.nodes)
        walk.unseen.addAll(read.keys)
        return true
    }

    /**
     * Adds the Views placed inside the Compose view [view], outlined as [area]: they are on top of it, as anywhere else.
     * Compose keeps them in one group of its own; each is judged by itself.
     */
    private fun visitPlaced(walk: Walk, view: ViewGroup, at: Place, unmasked: Boolean, area: ReplayOutline) {
        val inside = at.inside(view)
        for (i in 0 until view.childCount) {
            val child = view.getChildAt(i)
            val group = child as? ViewGroup
            if (group == null || group.visibility != View.VISIBLE || group.background != null || isGrey(group) || isPrivate(group)) {
                visitPlaced(walk, child, inside, unmasked, area)
                continue
            }
            val placed = inside.inside(group)
            for (n in 0 until group.childCount) visitPlaced(walk, group.getChildAt(n), placed, unmasked, area)
        }
    }

    /**
     * Adds [view], a child of [at], with its boxes on the outline's grid. When it, or anything in it, reaches into a place
     * Compose hides in [area] (`msPrivate()`), nothing of it is sent, also not what sticks out of it, and no tap on it is
     * kept. All of the place counts: a View doesn't know what Compose scrolled out of view. Its own box around the whole of
     * a place goes too: its colour may tell what was chosen.
     */
    private fun visitPlaced(walk: Walk, view: View, at: Place, unmasked: Boolean, area: ReplayOutline) {
        val start = walk.nodes.size
        visit(walk, view, at, unmasked, false)
        if (walk.nodes.size <= start) return
        val added = walk.nodes.subList(start, walk.nodes.size)
        val d = walk.density
        val box = at.boxOf(view)
        val own = listOf(box.left / d, box.top / d, box.width() / d, box.height() / d).map { it.toDouble() }
        if (area.secret.isNotEmpty() && (added.map { it.uncut ?: listOf(it.x, it.y, it.w, it.h) } + listOf(own)).any { (x, y, w, h) ->
                area.secret.any { x + SLACK < it.x + it.w && it.x + SLACK < x + w && y + SLACK < it.y + it.h && it.y + SLACK < y + h }
            }
        ) {
            added.mapTo(walk.unseen) { ReplayNode("grey", it.x, it.y, it.w, it.h) }
            added.clear()
            return
        }
        for (i in added.indices) added[i] = ComposeOutline.onGrid(added[i], (walk.width / d).toDouble())
    }

    /** True for the view Jetpack Compose draws a screen in (or a part of one). */
    private fun isCompose(view: View): Boolean = view.javaClass.name == COMPOSE_VIEW

    /**
     * The screen area in pixels that [view] and everything visible in it covers. A child may stick out of its
     * parent, or the parent may have no size of its own, so the view's own box isn't enough to hide a private area.
     */
    private fun areaCovered(walk: Walk, view: View, at: Place): RectF {
        val area = at.boxOf(view)
        // Children can't show outside a view that its parent, or its own scrolling, cuts to its box.
        val cut = (view.parent as? ViewGroup)?.clipChildren == true || view is ScrollView || view is HorizontalScrollView
        if (view !is ViewGroup || cut) return area
        val inside = at.inside(view)
        for (i in 0 until view.childCount) {
            val child = view.getChildAt(i)
            if (child.visibility != View.VISIBLE) continue
            if (walk.visits >= MAX_VISITS) return RectF(0f, 0f, walk.width.toFloat(), walk.height.toFloat())
            walk.visits += 1
            area.union(areaCovered(walk, child, inside))
        }
        return area
    }

    /** Appends one node, turning pixels into points (dp). The controller rounds the numbers. */
    private fun add(
        walk: Walk, kind: String, box: RectF, bg: String? = null, fg: String? = null, r: Double? = null,
        fs: Double? = null, tx: String? = null, unseen: Boolean = false,
    ) {
        val list = if (unseen) walk.unseen else walk.nodes
        if (list.size >= MAX_NODES) return
        val d = walk.density
        list.add(
            ReplayNode(
                kind, (box.left / d).toDouble(), (box.top / d).toDouble(), (box.width() / d).toDouble(),
                (box.height() / d).toDouble(), bg, fg, r, fs, tx,
            ),
        )
    }

    /** True when [view] carries the unmask marker: the tag key R.id.ms_unmask, or a tag string "ms-unmask...". */
    private fun hasUnmaskMarker(view: View): Boolean = hasMarker(view, R.id.ms_unmask, UNMASK)

    /** True when [view] is marked private: the tag key R.id.ms_private, or a tag string "ms-private...". */
    private fun isPrivate(view: View): Boolean = hasMarker(view, R.id.ms_private, PRIVATE)

    /** True when [view]'s tag under [key] is set, or its own tag is a string starting with [marker]. */
    private fun hasMarker(view: View, key: Int, marker: String): Boolean {
        val keyed = view.getTag(key)
        if (keyed == true || keyed == marker) return true
        val tag = view.tag
        return tag is String && tag.startsWith(marker)
    }

    /** True for views whose content can't be read or may be private: web, video, camera, maps, GL, Compose. */
    private fun isGrey(view: View): Boolean {
        if (view is WebView || view is SurfaceView || view is TextureView || view is VideoView) return true
        return greyCache.getOrPut(view.javaClass) {
            var c: Class<*>? = view.javaClass
            var found = false
            while (c != null && c != View::class.java && !found) {
                found = c.simpleName in GREY_NAMES
                c = c.superclass
            }
            found
        }
    }

    /** True when [field] hides what is typed (any password input type, or a password transformation). */
    private fun isPassword(field: EditText): Boolean {
        val type = field.inputType
        val cls = type and InputType.TYPE_MASK_CLASS
        val variation = type and InputType.TYPE_MASK_VARIATION
        if (cls == InputType.TYPE_CLASS_TEXT && (
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                )
        ) {
            return true
        }
        if (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) return true
        return field.transformationMethod is PasswordTransformationMethod
    }

    /** The background colour of [d] as "#rrggbb" / "#rrggbbaa", or null when it has none or it can't be read. */
    private fun colourOf(d: Drawable?): String? {
        val colour: Int? = when {
            d is ColorDrawable -> d.color
            d is GradientDrawable && Build.VERSION.SDK_INT >= 24 -> d.color?.defaultColor
            else -> null
        }
        if (colour == null || (colour ushr 24) == 0) return null
        return hex(colour)
    }

    /** The corner radius of a shape background in points, or null. */
    private fun radiusOf(d: Drawable?, density: Float): Double? {
        if (d !is GradientDrawable || Build.VERSION.SDK_INT < 24) return null
        val r = d.cornerRadius
        return if (r > 0f) (r / density).toDouble() else null
    }

    /** [argb] as "#rrggbb", or "#rrggbbaa" when it is not fully opaque. */
    private fun hex(argb: Int): String {
        val a = (argb ushr 24) and 0xff
        val rgb = String.format(Locale.ROOT, "#%06x", argb and 0xffffff)
        return if (a == 0xff) rgb else rgb + String.format(Locale.ROOT, "%02x", a)
    }

    /**
     * Adds the on-screen keyboard as a grey box at the bottom when it is shown. The keyboard is another app's
     * window, so it is found from the window's insets (exact from Android 11, a size guess before).
     */
    private fun addKeyboard(walk: Walk, root: View) {
        val insets: WindowInsets = root.rootWindowInsets ?: return
        val height: Int = if (Build.VERSION.SDK_INT >= 30) {
            if (!insets.isVisible(WindowInsets.Type.ime())) return
            insets.getInsets(WindowInsets.Type.ime()).bottom
        } else {
            @Suppress("DEPRECATION")
            val bottom = insets.systemWindowInsetBottom - insets.stableInsetBottom
            if (bottom < walk.height * 0.15f) return
            bottom
        }
        if (height <= 0) return
        val h = height.toFloat()
        val w = walk.width.toFloat()
        val top = walk.height - h
        // The keyboard always shows, even on a full frame: it replaces the last node.
        if (walk.nodes.size >= MAX_NODES) walk.nodes.removeAt(walk.nodes.size - 1)
        add(walk, "grey", RectF(0f, top, w, top + h))
    }
}

/**
 * Wraps an activity window's callback to notice taps for session replay. It only observes: every call goes to the
 * original callback unchanged, and the tap's position (in points) is handed to [onTap] when a finger goes down.
 * Taps on the keyboard or on another window (a dialog) never reach this window and are not seen.
 */
internal class ReplayTapObserver(
    /** The callback the window had before; everything is passed on to it. */
    val original: Window.Callback,
    private val density: Float,
    private val onTap: (x: Double, y: Double) -> Unit,
) : Window.Callback by original {
    /** Notes where a finger went down (its place in the window, in points), then lets the app handle the touch as usual. */
    override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
        if (event != null && event.actionMasked == MotionEvent.ACTION_DOWN) {
            try {
                val d = if (density > 0f) density else 1f
                onTap((event.x / d).toDouble(), (event.y / d).toDouble())
            } catch (_: Throwable) {
                // Analytics never breaks the app's touch handling.
            }
        }
        return original.dispatchTouchEvent(event)
    }
}
