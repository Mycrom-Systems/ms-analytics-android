// The Android side of session replay: turning the current activity's View tree into a wireframe (wire contract
// wv 1), a flat list of boxes, back to front, in absolute screen points (dp), and noticing taps. Ported from the
// React Native SDK's MsReplayCaptureModule.kt so both record plain Android Views alike. The screen is masked here,
// before anything leaves the main thread:
//   - EditText (any editable field) is an "input" box with no text; a password field is a "secure" box. Neither can
//     ever be unmasked.
//   - TextView text is kept only when the view or an ancestor carries the unmask marker (the tag key
//     R.id.ms_unmask, set by Analytics.unmask(view), or a view tag string starting "ms-unmask"); otherwise the label
//     is a "text" box with no text. The site's maskText setting removes even that text again (Replay.kt).
//   - WebView, SurfaceView, TextureView, VideoView, map views and camera previews are "grey" boxes.
//   - Jetpack Compose: an AndroidComposeView draws everything itself, so it is one opaque view to this walk. Reading
//     its semantics tree would need the Compose library (this SDK has no dependencies) or reflection into its
//     internals, and the accessibility tree is costly to build on the main thread; so the whole Compose area is one
//     "grey" box. Views around it are drawn as usual; Views placed inside Compose (AndroidView) are under the box.
//   - ImageView is an "image" box (never its pixels); a view with a background colour is a "box".
//   - Hidden, fully transparent, zero-size and off-screen views (and their children) are skipped. The on-screen
//     keyboard, when shown, is a grey box at the bottom.
//   - At most 400 nodes, 200 characters of text, and the walk stops after looking at 5,000 views.
// The replay controller (Replay.kt) decides when to call this (at most once a second, only with consent, the
// site's setting on and the session sampled) and checks the result again before anything is sent.
package com.metricsensei.analytics

import android.app.Activity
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
import android.widget.ImageView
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
    /** The most views looked at per capture, so a huge tree can't hold the main thread. */
    const val MAX_VISITS = 5000

    /**
     * Simple class names (of a view or any superclass) that are never readable: shown as grey boxes. Matched by
     * name so the SDK needs none of these libraries (maps, players, CameraX, ads, Jetpack Compose).
     */
    private val GREY_NAMES = setOf(
        "MapView", "GoogleMap", "PlayerView", "StyledPlayerView", "VideoView", "CameraView", "PreviewView",
        "GLSurfaceView", "AdView", "NativeAdView", "AndroidComposeView",
    )

    /** Per view class: true when the class (or a superclass) is in [GREY_NAMES]. Touched on the main thread only. */
    private val greyCache = HashMap<Class<*>, Boolean>()

    /** The state of one walk: the nodes so far, the views looked at, the density and the screen's size in px. */
    private class Walk(val density: Float, val screenW: Int, val screenH: Int) {
        val nodes = ArrayList<ReplayNode>()
        var visits = 0
    }

    /**
     * The wireframe of [activity]'s window, or null when the window has no focus (a dialog, a system sheet or
     * another app is in front: dialogs are separate windows and may hold anything, so nothing is captured).
     * Must run on the main thread.
     */
    fun capture(activity: Activity): ReplaySnapshot? {
        val window = activity.window ?: return null
        val root = window.decorView
        if (!root.hasWindowFocus() || root.width == 0 || root.height == 0) return null
        val metrics = activity.resources.displayMetrics
        val density = if (metrics.density > 0f) metrics.density else 1f
        val walk = Walk(density, metrics.widthPixels, metrics.heightPixels)
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        // The root's own left/top and translation are added back in visit(), so start from its parent's origin.
        visit(walk, root, loc[0] - root.left - root.translationX, loc[1] - root.top - root.translationY, false)
        addKeyboard(walk, root)
        return ReplaySnapshot(walk.nodes, (walk.screenW / density).toDouble(), (walk.screenH / density).toDouble())
    }

    /** Adds [view] (and, unless it is a leaf kind, its children) whose parent's content starts at ([ox], [oy]) px. */
    private fun visit(walk: Walk, view: View, ox: Float, oy: Float, unmaskedAbove: Boolean) {
        if (walk.nodes.size >= MAX_NODES || walk.visits >= MAX_VISITS) return
        walk.visits += 1
        if (view.visibility != View.VISIBLE || view.alpha <= 0f || view.width <= 0 || view.height <= 0) return
        val left = ox + view.left + view.translationX
        val top = oy + view.top + view.translationY
        val right = left + view.width * view.scaleX
        val bottom = top + view.height * view.scaleY
        if (right <= 0 || bottom <= 0 || left >= walk.screenW || top >= walk.screenH) return
        val unmasked = unmaskedAbove || hasUnmaskMarker(view)
        when {
            isGrey(view) -> {
                add(walk, "grey", left, top, right, bottom)
                return
            }
            view is EditText -> {
                // Anything typed is never sent, whatever the marker says.
                val kind = if (isPassword(view)) "secure" else "input"
                add(walk, kind, left, top, right, bottom, bg = colourOf(view.background))
                return
            }
            view is TextView -> {
                val text = if (unmasked) view.text?.toString()?.take(MAX_TEXT)?.takeIf { it.isNotBlank() } else null
                add(
                    walk, "text", left, top, right, bottom,
                    bg = colourOf(view.background),
                    fg = hex(view.currentTextColor),
                    fs = (view.textSize / walk.density).toDouble(),
                    tx = text,
                )
                return
            }
            view is ImageView -> {
                add(walk, "image", left, top, right, bottom)
                return
            }
            else -> {
                val bg = colourOf(view.background)
                if (bg != null) add(walk, "box", left, top, right, bottom, bg = bg, r = radiusOf(view.background, walk.density))
            }
        }
        if (view is ViewGroup) {
            val cx = left - view.scrollX
            val cy = top - view.scrollY
            for (i in 0 until view.childCount) {
                if (walk.nodes.size >= MAX_NODES || walk.visits >= MAX_VISITS) return
                visit(walk, view.getChildAt(i), cx, cy, unmasked)
            }
        }
    }

    /** Appends one node, turning pixels into points (dp). The controller rounds the numbers. */
    private fun add(
        walk: Walk, kind: String, left: Float, top: Float, right: Float, bottom: Float,
        bg: String? = null, fg: String? = null, r: Double? = null, fs: Double? = null, tx: String? = null,
    ) {
        if (walk.nodes.size >= MAX_NODES) return
        val d = walk.density
        walk.nodes.add(
            ReplayNode(
                kind, (left / d).toDouble(), (top / d).toDouble(), ((right - left) / d).toDouble(),
                ((bottom - top) / d).toDouble(), bg, fg, r, fs, tx,
            ),
        )
    }

    /** True when [view] carries the unmask marker: the tag key R.id.ms_unmask, or a tag string "ms-unmask...". */
    private fun hasUnmaskMarker(view: View): Boolean {
        val keyed = view.getTag(R.id.ms_unmask)
        if (keyed == true || keyed == UNMASK) return true
        val tag = view.tag
        return tag is String && tag.startsWith(UNMASK)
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
            if (bottom < walk.screenH * 0.15f) return
            bottom
        }
        if (height <= 0) return
        val h = height.toFloat()
        val w = walk.screenW.toFloat()
        val top = walk.screenH - h
        // The keyboard always shows, even on a full frame: it replaces the last node.
        if (walk.nodes.size >= MAX_NODES) walk.nodes.removeAt(walk.nodes.size - 1)
        add(walk, "grey", 0f, top, w, top + h)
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
    /** Notes where a finger went down (screen position, in points), then lets the app handle the touch as usual. */
    override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
        if (event != null && event.actionMasked == MotionEvent.ACTION_DOWN) {
            try {
                val d = if (density > 0f) density else 1f
                onTap((event.rawX / d).toDouble(), (event.rawY / d).toDouble())
            } catch (_: Throwable) {
                // Analytics never breaks the app's touch handling.
            }
        }
        return original.dispatchTouchEvent(event)
    }
}
