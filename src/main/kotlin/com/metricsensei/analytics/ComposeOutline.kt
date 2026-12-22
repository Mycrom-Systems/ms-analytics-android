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
//   - Text is a bar: its place, a width rounded up so it doesn't give the text away, and never a character, unless the
//     app marked that very text with `Modifier.msUnmask()` and the site shows text.
//   - A field someone can type in is one empty box. Nothing below it is looked at, so it looks the same empty or full.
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
    /** An outline that takes longer than this, in nanoseconds, is given up: the main thread belongs to the app. */
    private const val MAX_NANOS = 8_000_000L
    /** The most semantics nodes looked at. */
    private const val MAX_VISITS = 2000
    /** A hidden text's width is rounded up to a multiple of this many points. */
    private const val TEXT_STEP = 16.0
    /** The colour of a button or anything else that can be tapped (Compose doesn't say its own). */
    private const val BUTTON = "#e4e8ee"

    /** The time in nanoseconds, for [MAX_NANOS]; tests set their own. */
    var clock: () -> Long = System::nanoTime

    /** Thrown to give up: the area then stays one grey box. */
    private class TooMuch : RuntimeException()

    /** One read of a Compose view: its nodes so far, how many it may have and when it must be done. */
    private class Walk(val density: Float, val showText: Boolean, val room: Int) {
        val nodes = ArrayList<ReplayNode>()
        val until = clock() + MAX_NANOS
        var visits = 0
    }

    /**
     * The outline of [view] (a Compose view whose left top corner is at [left], [top] pixels in the window), back to
     * front, or null when it can't be read, takes too long or needs more than [room] nodes. [showText] false means no
     * text is read at all. Main thread only.
     */
    fun read(view: View, left: Float, top: Float, density: Float, showText: Boolean, room: Int): List<ReplayNode>? = try {
        val root = (view as RootForTest).semanticsOwner.unmergedRootSemanticsNode
        val walk = Walk(density, showText, room)
        // Boxes come in the window's coordinates: move them by where the walk found the root.
        val origin = root.positionInWindow
        for (child in root.children) visit(walk, child, left - origin.x, top - origin.y)
        walk.nodes
    } catch (_: Throwable) {
        // Also LinkageError: a Compose version without one of these classes or methods.
        null
    }

    /** Adds [node] and, unless it is a leaf kind, what is in it. ([dx], [dy]) moves them to where the walk found the root. */
    private fun visit(walk: Walk, node: SemanticsNode, dx: Float, dy: Float) {
        walk.visits += 1
        if (walk.visits > MAX_VISITS || clock() > walk.until) throw TooMuch()
        val box = node.boundsInWindow
        val shows = box.width > 0 && box.height > 0
        val has = node.config
        /** Adds one node of [kind] covering [box]. */
        fun add(kind: String, bg: String? = null, r: Double? = null, tx: String? = null, width: Double? = null) {
            if (!shows) return
            if (walk.nodes.size >= walk.room) throw TooMuch()
            val d = walk.density
            // All of it, also what is scrolled out of view: a keypad is told by keys of one size.
            val at = node.positionInWindow
            val size = node.size
            val cut = abs(size.width - box.width) > 1 || abs(size.height - box.height) > 1
            walk.nodes.add(
                ReplayNode(
                    kind, ((box.left + dx) / d).toDouble(), ((box.top + dy) / d).toDouble(),
                    width ?: (box.width / d).toDouble(), (box.height / d).toDouble(), bg = bg, r = r, tx = tx,
                    uncut = if (!cut) null else listOf(
                        ((at.x + dx) / d).toDouble(), ((at.y + dy) / d).toDouble(),
                        (size.width / d).toDouble(), (size.height / d).toDouble(),
                    ),
                ),
            )
        }
        val editable = SemanticsProperties.EditableText in has || SemanticsActions.SetText in has
        when {
            // Hidden from accessibility services with clearAndSetSemantics: what is really there isn't known.
            PrivateKey in has || has.isClearingSemantics -> return add("grey")
            SemanticsProperties.Password in has -> return add("secure")
            editable -> return add("input")
        }
        if (SemanticsActions.OnClick in has) add("box", bg = BUTTON, r = 8.0)
        if (SemanticsProperties.Role in has && has.getOrNull(SemanticsProperties.Role) == Role.Image) add("image")
        if (SemanticsProperties.Text in has) {
            // The text itself is read only when it will be sent.
            val shown = walk.showText && UnmaskKey in has
            val tx = if (shown) has.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text } else null
            val full = (box.width / walk.density).toDouble()
            add("text", tx = tx, width = if (tx == null) ceil(full / TEXT_STEP) * TEXT_STEP else full)
        }
        for (child in node.children) visit(walk, child, dx, dy)
    }
}
