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
//   - Text is a bar: its two ends moved out to a grid, so they don't give the text away, and never a character, unless
//     the app marked that very text with `Modifier.msUnmask()` and the site shows text.
//   - A field someone can type in is one empty box, as wide as the Compose area and always as high, because it may grow
//     with what is typed. Nothing below it is looked at, so it looks the same empty or full.
//   - `Modifier.msPrivate()`, and anything the app hides from accessibility services, is one grey box.
//   - Descriptions, states (checked, selected, progress) and test tags are never read.
package com.metricsensei.analytics

import android.view.View
import androidx.compose.ui.Modifier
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
    /** A hidden text's bar begins and ends at a multiple of this many points. */
    private const val TEXT_STEP = 16.0
    /** How high every field is, in points. */
    private const val FIELD_HEIGHT = 48.0
    /** The colour of a button or anything else that can be tapped (Compose doesn't say its own). */
    private const val BUTTON = "#e4e8ee"

    /** The time in nanoseconds, for [MAX_NANOS]; tests set their own. */
    var clock: () -> Long = System::nanoTime

    /** Thrown to give up: the area then stays one grey box. */
    private class TooMuch : RuntimeException()

    /**
     * What a Compose view shows: the [nodes] to send, and what a tap is judged by. [judged] is the same, back to front,
     * with a box for everything else Compose tells about, though not what it is; [keys] are the pictures, as boxes: each
     * could be one key of a keypad.
     */
    class Read(val nodes: List<ReplayNode>, val judged: List<ReplayNode>, val keys: List<ReplayNode>)

    /** One read of a Compose view: what was found so far, how many nodes it may have and when it must be done. */
    private class Walk(
        val density: Float, val showText: Boolean, val room: Int, val left: Double, val width: Double, val until: Long,
    ) {
        val nodes = ArrayList<ReplayNode>()
        val judged = ArrayList<ReplayNode>()
        val keys = ArrayList<ReplayNode>()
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
        val walk = Walk(
            density, showText, room, (left / density).toDouble(), (view.width / density).toDouble(), clock() + nanos,
        )
        val root = (view as RootForTest).semanticsOwner.unmergedRootSemanticsNode
        // Boxes come in the window's coordinates: move them by where the walk found the root.
        val origin = root.positionInWindow
        for (child in root.children) visit(walk, child, left - origin.x, top - origin.y)
        Read(walk.nodes, walk.judged, walk.keys)
    } catch (_: Throwable) {
        // Also LinkageError: a Compose version without one of these classes or methods.
        null
    }

    /** The hidden text [n] with its ends moved out to the grid. Its real place stays in `uncut`, which is never sent. */
    private fun bar(n: ReplayNode): ReplayNode {
        val left = floor(n.x / TEXT_STEP) * TEXT_STEP
        val right = ceil((n.x + n.w) / TEXT_STEP) * TEXT_STEP
        return n.copy(x = left, w = right - left, uncut = n.uncut ?: listOf(n.x, n.y, n.w, n.h))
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
        /** Adds [n], when it shows. */
        fun add(n: ReplayNode) {
            if (!shows) return
            if (walk.nodes.size >= walk.room) throw TooMuch()
            walk.nodes.add(n)
            walk.judged.add(n)
        }
        /** Adds a field: as wide as the area and always as high, so it looks the same whatever is in it. */
        fun addField(kind: String) {
            val whole = place(kind)
            add(ReplayNode(kind, walk.left, whole.uncut?.get(1) ?: whole.y, walk.width, FIELD_HEIGHT))
        }
        val editable = SemanticsProperties.EditableText in has || SemanticsActions.SetText in has
        when {
            // Hidden from accessibility services with clearAndSetSemantics: what is really there isn't known.
            PrivateKey in has || has.isClearingSemantics -> return add(place("grey"))
            SemanticsProperties.Password in has -> return addField("secure")
            editable -> return addField("input")
        }
        val before = walk.judged.size
        if (SemanticsActions.OnClick in has) add(place("box", bg = BUTTON, r = 8.0))
        if (SemanticsProperties.Role in has && has.getOrNull(SemanticsProperties.Role) == Role.Image) {
            add(place("image"))
            if (shows) walk.keys.add(place("box"))
        }
        if (SemanticsProperties.Text in has) {
            // The text itself is read only when it will be sent.
            val shown = walk.showText && UnmaskKey in has
            val tx = if (shown) has.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text } else null
            add(place("text", tx = tx).let { if (tx == null) bar(it) else it })
        }
        // Something is here that isn't told what it is, and it may cover what came before it.
        if (shows && walk.judged.size == before) walk.judged.add(place("box"))
        for (child in node.children) visit(walk, child, dx, dy)
    }
}
