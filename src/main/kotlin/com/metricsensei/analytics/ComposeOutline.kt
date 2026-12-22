// Session replay's outline of a Jetpack Compose area: boxes where its texts, buttons, images and fields are. Used only
// when the site turned it on for the app; otherwise the area stays one grey box.
//
// Compose draws a whole screen in one Android view, so the walk in ReplayCapture.kt sees nothing inside it. What is on
// the screen is in Compose's semantics tree (what accessibility services and UI tests use), which this file reads
// through Compose's public classes. The SDK has no dependency on Compose: this is compiled against it, but the
// library comes from the app, and an app without Compose never loads this file. A Compose version it can't read
// throws, and the area is then one grey box.
//
// What may leave the phone is decided here, and nothing is read that isn't sent:
//   - Text is a bar, never a character, unless the app marked that very text with `Modifier.msUnmask()` and the site
//     shows text. The left and right of bars, buttons and pictures are moved out to a grid, so they don't give a text away.
//   - A field someone can type in is one empty box, as wide as the Compose area and always as high, because it may grow
//     with what is typed. Nothing below it is looked at, so it looks the same empty or full.
//   - `Modifier.msPrivate()`, and anything the app hides from accessibility services, is one grey box.
//   - Descriptions, states (checked, selected, progress) and test tags are never read.
package com.metricsensei.analytics

import android.view.View
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** The semantics key of [msPrivate]. */
private val PrivateKey = SemanticsPropertyKey<Boolean>("MsPrivate")

/** The semantics key of [msUnmask]. */
private val UnmaskKey = SemanticsPropertyKey<Boolean>("MsUnmask")

/**
 * Hides this composable and everything in it in session replay: one grey box, nothing in it is read and no tap on it
 * is recorded. For PIN pads, card and health details, and screens where a choice itself is personal.
 */
fun Modifier.msPrivate(): Modifier = semantics { this[PrivateKey] = true }

/**
 * Lets session replay show the words of this one `Text`. Only for fixed words such as a heading or a button's label:
 * never a name, a message or account details. The site's "hide all text" setting overrides it.
 */
fun Modifier.msUnmask(): Modifier = semantics { this[UnmaskKey] = true }

/** Reads one Compose view; see the file comment. */
internal object ComposeOutline {
    /** All outlines of one capture may take this long, in nanoseconds: the main thread belongs to the app. */
    const val MAX_NANOS = 8_000_000L
    /** The most semantics nodes looked at. */
    private const val MAX_VISITS = 2000
    /** The most places of private things: each is compared with every View in the area. */
    private const val MAX_SECRET = 300
    /** Everything in an outline begins and ends at a multiple of this many points. */
    private const val STEP = 16.0
    /** How high every field is, in points. */
    private const val FIELD_HEIGHT = 48.0
    /** The colour of a button or anything else that can be tapped (Compose doesn't say its own). */
    private const val BUTTON = "#e4e8ee"

    /** The time in nanoseconds, for [MAX_NANOS]; tests set their own. */
    var clock: () -> Long = System::nanoTime

    /** Thrown to give up: the area then stays one grey box. */
    private class TooMuch : RuntimeException()

    /**
     * What a Compose view shows: the [nodes] to send, and what the phone keeps to itself. [judged] is what a tap is judged
     * by, back to front: the same things where they really are, and an [ReplayOutline.UNKNOWN] for everything else Compose
     * tells about, though not what it is. [keys] are the pictures and the unknown things, as boxes: each could be one key
     * of a keypad; and a grey box around all that a private place shows, also outside it: no tap there is kept. [secret] is all of every private place and of what is in it, also what is scrolled out of view.
     */
    class Read(
        val nodes: List<ReplayNode>, val judged: List<ReplayNode>, val keys: List<ReplayNode>,
        val secret: List<ReplayNode>,
    )

    /** One read of a Compose view: what was found so far, how many nodes it may have and when it must be done. */
    private class Walk(
        val density: Float, val showText: Boolean, val room: Int, val left: Double, val width: Double,
        val window: Double, val until: Long,
    ) {
        val nodes = ArrayList<ReplayNode>()
        val judged = ArrayList<ReplayNode>()
        val keys = ArrayList<ReplayNode>()
        val secret = ArrayList<ReplayNode>()
        var visits = 0
    }

    /**
     * The outline of [view] (a Compose view whose left top corner is at [left], [top] pixels in the window), back to
     * front, or null when it can't be read, takes more than [nanos] or needs more than [room] nodes. [showText] false
     * means no text is read at all. Main thread only.
     */
    fun read(
        view: View, left: Float, top: Float, density: Float, showText: Boolean, room: Int, nanos: Long = MAX_NANOS,
    ): Read? = try {
        val window = (view.rootView.width / density).toDouble()
        val area = onGrid(
            ReplayNode("box", (left / density).toDouble(), 0.0, (view.width / density).toDouble(), 0.0), window,
        )
        val walk = Walk(density, showText, room, area.x, area.w, window, clock() + nanos)
        val root = (view as RootForTest).semanticsOwner.unmergedRootSemanticsNode
        // Boxes come in the window's coordinates: move them by where the walk found the root.
        val origin = root.positionInWindow
        for (child in root.children) visit(walk, child, left - origin.x, top - origin.y)
        Read(walk.nodes, walk.judged, walk.keys, walk.secret)
    } catch (_: Throwable) {
        // Also LinkageError: a Compose version without one of these classes or methods.
        null
    }

    /**
     * [n] with its left and right moved out to the grid, but not out of the window, [window] points wide: a text's width,
     * or that of a button around it, would give the text away. Its real place stays in `uncut`, which is never sent.
     * Fields and texts whose words show stay as they are.
     */
    fun onGrid(n: ReplayNode, window: Double): ReplayNode {
        if (n.tx != null || n.k !in listOf("box", "text", "image", "grey")) return n
        val l = max(floor(n.x / STEP) * STEP, min(0.0, n.x))
        val r = min(ceil((n.x + n.w) / STEP) * STEP, max(window, n.x + n.w))
        return n.copy(x = l, w = r - l, uncut = n.uncut ?: listOf(n.x, n.y, n.w, n.h))
    }

    /**
     * All of [node] in points, also what is scrolled out of view, as a grey box. A View placed in it has the size it had
     * before the app scaled or turned it, so both sizes count. ([dx], [dy]) as in [visit]. Gives up when Compose can't
     * tell: nothing could be hidden by such a place.
     */
    private fun whole(node: SemanticsNode, density: Float, dx: Float, dy: Float): ReplayNode {
        val at = node.positionInWindow
        val shown = node.boundsInWindow
        val w = node.size.width.toFloat()
        val h = node.size.height.toFloat()
        // How far one pixel to the right and one down really go.
        val inside = node.layoutInfo.coordinates
        val zero = inside.localToWindow(Offset.Zero)
        val right = (inside.localToWindow(Offset(1f, 0f)) - zero) * w
        val down = (inside.localToWindow(Offset(0f, 1f)) - zero) * h
        val corners = listOf(at, at + Offset(w, h), at + right, at + down, at + right + down)
        val xs = corners.map { it.x } + if (shown.isEmpty) emptyList() else listOf(shown.left, shown.right)
        val ys = corners.map { it.y } + if (shown.isEmpty) emptyList() else listOf(shown.top, shown.bottom)
        if ((xs + ys).any { !it.isFinite() }) throw TooMuch()
        return ReplayNode(
            "grey", ((xs.minOf { it } + dx) / density).toDouble(), ((ys.minOf { it } + dy) / density).toDouble(),
            ((xs.maxOf { it } - xs.minOf { it }) / density).toDouble(),
            ((ys.maxOf { it } - ys.minOf { it }) / density).toDouble(),
        )
    }

    /**
     * Notes the places of the private [node] and of everything in it, none of which is sent: a list may have scrolled a
     * View out of its own box, or the app may have moved it there. No tap is kept on the area around all that shows.
     */
    private fun hide(walk: Walk, node: SemanticsNode, dx: Float, dy: Float) {
        val shown = hide(walk, node, dx, dy, null) ?: return
        if (walk.keys.size >= walk.room) throw TooMuch()
        val d = walk.density
        walk.keys.add(
            ReplayNode(
                "grey", ((shown.left + dx) / d).toDouble(), ((shown.top + dy) / d).toDouble(),
                (shown.width / d).toDouble(), (shown.height / d).toDouble(),
            ),
        )
    }

    /**
     * The same for [node] in a private node whose whole place is [outer] (null: it is the private one itself). Returns the
     * rectangle in the window around what shows of it, or null when nothing does.
     */
    private fun hide(walk: Walk, node: SemanticsNode, dx: Float, dy: Float, outer: ReplayNode?): Rect? {
        walk.visits += 1
        if (walk.visits > MAX_VISITS || clock() > walk.until) throw TooMuch()
        val all = whole(node, walk.density, dx, dy)
        if (outer == null || all.x < outer.x || all.y < outer.y || all.x + all.w > outer.x + outer.w ||
            all.y + all.h > outer.y + outer.h
        ) {
            if (walk.secret.size >= MAX_SECRET) throw TooMuch()
            walk.secret.add(all)
        }
        var shown = node.boundsInWindow.takeIf { it.width > 0 && it.height > 0 }
        for (child in node.children) {
            val more = hide(walk, child, dx, dy, outer ?: all) ?: continue
            shown = shown?.let {
                Rect(min(it.left, more.left), min(it.top, more.top), max(it.right, more.right), max(it.bottom, more.bottom))
            } ?: more
        }
        return shown
    }

    /** True when the app hides what is in [node]: marked private, or taken from accessibility services. */
    private fun isPrivate(node: SemanticsNode) = node.config.let { PrivateKey in it || it.isClearingSemantics }

    /** Notes the private places in the field [node]: nothing else in it is looked at. */
    private fun hideInField(walk: Walk, node: SemanticsNode, dx: Float, dy: Float) {
        for (child in node.children) {
            walk.visits += 1
            if (walk.visits > MAX_VISITS || clock() > walk.until) throw TooMuch()
            if (isPrivate(child)) hide(walk, child, dx, dy) else hideInField(walk, child, dx, dy)
        }
    }

    /** Adds [node] and, unless it is a leaf kind, what is in it. ([dx], [dy]) moves them to where the walk found the root. */
    private fun visit(walk: Walk, node: SemanticsNode, dx: Float, dy: Float) {
        walk.visits += 1
        if (walk.visits > MAX_VISITS || clock() > walk.until) throw TooMuch()
        val box = node.boundsInWindow
        val shows = box.width > 0 && box.height > 0
        val has = node.config
        val d = walk.density
        /** The place of [node], as one node of [kind]. */
        fun place(kind: String, bg: String? = null, r: Double? = null, tx: String? = null): ReplayNode {
            // All of it, also what is scrolled out of view: a keypad is told by keys of one size.
            val at = node.positionInWindow
            val size = node.size
            val cut = abs(size.width - box.width) > 1 || abs(size.height - box.height) > 1
            return ReplayNode(
                kind, ((box.left + dx) / d).toDouble(), ((box.top + dy) / d).toDouble(),
                (box.width / d).toDouble(), (box.height / d).toDouble(), bg = bg, r = r, tx = tx,
                uncut = if (!cut) null else listOf(
                    ((at.x + dx) / d).toDouble(), ((at.y + dy) / d).toDouble(),
                    (size.width / d).toDouble(), (size.height / d).toDouble(),
                ),
            )
        }
        /** Adds [n], when it shows. [real] is the same thing where it really is. */
        fun add(n: ReplayNode, real: ReplayNode = n) {
            if (!shows) return
            if (walk.nodes.size >= walk.room) throw TooMuch()
            walk.nodes.add(onGrid(n, walk.window))
            walk.judged.add(real)
        }
        /** Adds a box that could be a key, for the keypad search only. */
        fun addKey() {
            if (walk.keys.size >= walk.room) throw TooMuch()
            walk.keys.add(place("box"))
        }
        /** Adds a field: as wide as the area and always as high, so it looks the same whatever is in it. */
        fun addField(kind: String) {
            val whole = place(kind)
            add(ReplayNode(kind, walk.left, whole.uncut?.get(1) ?: whole.y, walk.width, FIELD_HEIGHT), whole)
        }
        val editable = SemanticsProperties.EditableText in has || SemanticsActions.SetText in has
        when {
            // Hidden from accessibility services with clearAndSetSemantics: what is really there isn't known.
            isPrivate(node) -> {
                add(place("grey"))
                return hide(walk, node, dx, dy)
            }
            SemanticsProperties.Password in has || editable -> {
                addField(if (SemanticsProperties.Password in has) "secure" else "input")
                return hideInField(walk, node, dx, dy)
            }
        }
        val before = walk.judged.size
        if (SemanticsActions.OnClick in has) add(place("box", bg = BUTTON, r = 8.0))
        if (SemanticsProperties.Role in has && has.getOrNull(SemanticsProperties.Role) == Role.Image) {
            add(place("image"))
            if (shows) addKey()
        }
        if (SemanticsProperties.Text in has) {
            // The text itself is read only when it will be sent.
            val shown = walk.showText && UnmaskKey in has
            val tx = if (shown) has.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text } else null
            add(place("text", tx = tx))
        }
        // Something is here that isn't told what it is, and it may cover what came before it.
        if (shows && walk.judged.size == before) {
            walk.judged.add(place(ReplayOutline.UNKNOWN))
            addKey()
        }
        for (child in node.children) visit(walk, child, dx, dy)
    }
}
