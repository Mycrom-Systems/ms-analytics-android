// What replay hides because of where it is on the screen: number pads the app draws itself, and taps that could give
// away what was typed on one.
//
// The phone's own keyboard is another window, so its keys never reach the SDK. A PIN pad drawn by the app is made of
// ordinary buttons: with their places known, tap positions spell the PIN. So a group of boxes laid out like a keypad
// is sent as one grey box, and a tap that lands on anything grey (a keypad, a private area, a web view, a map) is
// never kept. When in doubt the tap is dropped.
//
// The rules are the same in all four SDKs (React Native `privacy.ts`, iOS `ReplayPrivacy.swift`, Flutter
// `replay_privacy.dart`), checked by the shared cases in `tap_vectors.json`: change them together.
package com.metricsensei.analytics

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** Finds keypads in a wireframe and decides which taps may be kept; see the file comment. */
internal object ReplayPrivacy {
    /** A key is at least this big, in points. */
    private const val MIN_W = 4.0
    private const val MIN_H = 8.0
    /** A key is at most this big, in points, or this share of the window when that is more (bigger things are cards). */
    private const val MAX_W = 360.0
    private const val MAX_W_SHARE = 0.36
    private const val MAX_H = 160.0
    private const val MAX_H_SHARE = 0.2
    /** Centres this close, in points, are in the same column; in the same row also when they are a quarter key apart. */
    private const val NEAR = 8.0
    /** Fewest keys in only two columns that make a keypad: all ten digits, five rows of two. */
    private const val MIN_KEYS_OF_TWO = 10
    /** Fewest keys that make a keypad: the digits 1 to 9, less two that are made differently or don't show. */
    private const val MIN_KEYS = 7
    /** This many keys in one row are a row of digits, a letter keyboard or a calendar. */
    private const val LONG_ROW = 7
    /** Rows of one keypad are at most this far apart, in points, or this share of the window. */
    private const val MAX_PITCH = 220.0
    private const val MAX_PITCH_SHARE = 0.3
    /** A key by itself (a 0) this many rows above or below the others still belongs to them. */
    private const val LONER = 2.5
    /** The most comparisons for one screen: the search runs on the thread the app draws on. */
    private const val MAX_WORK = 60_000
    /**
     * The highest thing in an outline a tap is kept on, in points: a key, a button or a row of a list. Anything higher
     * could be a keypad drawn as one thing.
     */
    private const val ROW_HEIGHT = 72.0

    /** A rectangle in screen points: left, top, right and bottom. */
    private class Area(val l: Double, val t: Double, val r: Double, val b: Double) {
        /** True when this and [o] share a point. */
        fun touches(o: Area) = l <= o.r && o.l <= r && t <= o.b && o.t <= b

        /** The rectangle around this and [o]. */
        fun with(o: Area) = Area(min(l, o.l), min(t, o.t), max(r, o.r), max(b, o.b))
    }

    /** One possible key: its centre and size. */
    private class Cell(val x: Double, val y: Double, val w: Double, val h: Double)

    /** What one search may still spend, and the furthest apart two rows may be. */
    private class Search(var work: Int, val pitch: Double) {
        /** Counts [n] comparisons. False once there were too many: the search is given up. */
        fun spend(n: Int): Boolean {
            work -= n
            return work >= 0
        }
    }

    /**
     * [nodes] with every keypad replaced by one grey box, on top. The same list when there is none. Null when there was
     * too much to search: a keypad may be there, so the screen must be treated as one that couldn't be read whole.
     */
    fun hideKeypads(nodes: List<ReplayNode>): List<ReplayNode>? {
        val areas = keypads(nodes) ?: return null
        if (areas.isEmpty()) return nodes
        // One box around areas that overlap, so the same pad found twice (keys and their labels) is one box.
        val merged = ArrayList<Area>()
        for (area in areas) {
            var a = area
            while (true) {
                val at = merged.indexOfFirst { it.touches(a) }
                if (at < 0) break
                a = a.with(merged.removeAt(at)) // the bigger box may reach one that was passed over: look again
            }
            merged.add(a)
        }
        val out = ArrayList<ReplayNode>()
        nodes.filterTo(out) { n -> merged.none { within(n, it) } }
        merged.mapTo(out) { ReplayNode("grey", tenth(it.l), tenth(it.t), tenth(it.r - it.l), tenth(it.b - it.t)) }
        return out
    }

    /**
     * True when a tap at ([x], [y]) may be kept, given [screen] as it was when the finger went down. False when it was
     * cut short, on anything grey, and in an outlined area where the front thing under the finger isn't known, or it or a
     * picture behind it is higher than a key or a row: what is drawn there could be a keypad.
     */
    fun tapAllowed(screen: ReplaySnapshot, x: Double, y: Double): Boolean =
        screen.whole && hideKeypads(screen.nodes + screen.unseen)?.let { tapAllowed(it, x, y) } == true &&
            screen.outlines.all { o ->
                val hit = o.judged.filter { covers(it, x, y) }
                !covers(o.area, x, y) || (
                    hit.isNotEmpty() && hit.last().k != ReplayOutline.UNKNOWN && !isHigh(hit.last()) &&
                        hit.none { it.k == "image" && isHigh(it) }
                    )
            }

    /** True when all of [n], also what is scrolled out of view, is higher than a key or a row. */
    private fun isHigh(n: ReplayNode) = max(n.h, n.uncut?.get(3) ?: 0.0) > ROW_HEIGHT

    /** True when ([x], [y]) is on [n]. */
    private fun covers(n: ReplayNode, x: Double, y: Double) = x >= n.x && x <= n.x + n.w && y >= n.y && y <= n.y + n.h

    /**
     * True when a tap at ([x], [y]) may be kept, given the screen as it was when the finger went down ([nodes],
     * after [hideKeypads]). False on anything grey (a keypad, a private area, a web view, a map or anything else that
     * can't be read) and on a password field.
     */
    fun tapAllowed(nodes: List<ReplayNode>, x: Double, y: Double): Boolean =
        nodes.none { (it.k == "grey" || it.k == "secure") && covers(it, x, y) }

    /** [v] rounded to one decimal place. */
    private fun tenth(v: Double): Double = Math.round(v * 10.0) / 10.0

    /** True when [n]'s centre is in [a] and it isn't something bigger behind it (a card, the background). */
    private fun within(n: ReplayNode, a: Area): Boolean {
        val x = n.x + n.w / 2
        val y = n.y + n.h / 2
        return x >= a.l && x <= a.r && y >= a.t && y <= a.b && n.w * n.h <= (a.r - a.l) * (a.b - a.t)
    }

    /**
     * Every area of [nodes] laid out like a keypad. Only boxes and labels count: a grid of photos isn't one. Null when
     * there was too much to look through.
     */
    private fun keypads(nodes: List<ReplayNode>): List<Area>? {
        // The window reaches at least as far as what is in it.
        val width = nodes.maxOfOrNull { it.x + it.w } ?: 0.0
        val height = nodes.maxOfOrNull { it.y + it.h } ?: 0.0
        val widths = MIN_W..max(MAX_W, MAX_W_SHARE * width)
        val heights = MIN_H..max(MAX_H, MAX_H_SHARE * height)
        val cells = nodes.filter { it.k == "box" || it.k == "text" }
            .map { n ->
                val (x, y, w, h) = n.uncut ?: listOf(n.x, n.y, n.w, n.h)
                Cell(x + w / 2, y + h / 2, w, h)
            }
            .filter { it.w in widths && it.h in heights }
        val found = ArrayList<Area>()
        if (cells.size < MIN_KEYS) return found
        val search = Search(MAX_WORK, max(MAX_PITCH, MAX_PITCH_SHARE * height))
        // Widths a fifth apart find the same keys, so only one of them is tried.
        val seeds = cells.distinctBy { Math.round(it.h) to floor(ln(it.w) / ln(1.2)) }
        val seen = HashSet<List<Int>>()
        for (seed in seeds) {
            if (!search.spend(cells.size)) return null
            // Keys share a height; a label's width depends on its digit ("1" is narrower than "8").
            val alike = cells.indices.filter {
                val c = cells[it]
                abs(c.h - seed.h) <= 0.2 * seed.h && c.w >= 0.5 * seed.w && c.w <= 2 * seed.w
            }
            if (alike.size < MIN_KEYS || !seen.add(alike)) continue
            if (!keypadsIn(alike.map { cells[it] }, search, found)) return null
        }
        return found
    }

    /** Adds the keypads among cells of one size to [found]. False when that was too much work. */
    private fun keypadsIn(cells: List<Cell>, search: Search, found: MutableList<Area>): Boolean {
        val rows = rowsOf(cells)
        val centres = rows.map(::columnsOf)
        for ((i, row) in rows.withIndex()) {
            if (centres[i].size >= LONG_ROW) found.add(around(row, NEAR, row.maxOf { it.h }))
        }
        val tried = HashSet<List<Long>>()
        for (template in centres) {
            for (columns in if (template.size == 2) listOf(template) else evenRuns(template)) {
                if (!tried.add(columns.map { Math.round(it) })) continue
                if (!search.spend(cells.size + rows.size * columns.size)) return false
                gridsIn(rows, centres, columns, search.pitch, found)
            }
        }
        return true
    }

    /**
     * Adds the blocks of rows whose keys stand in [columns] and are enough to be a keypad. [centres] are the rows'
     * centres; rows more than [pitch] apart aren't one block.
     */
    private fun gridsIn(
        rows: List<List<Cell>>, centres: List<List<Double>>, columns: List<Double>, pitch: Double,
        found: MutableList<Area>,
    ) {
        val block = ArrayList<Int>()
        var keys = 0
        fun finish() {
            keypadArea(rows, centres, block, keys, columns)?.let(found::add)
            block.clear()
            keys = 0
        }
        for (i in rows.indices) {
            val count = matches(centres[i], columns)
            if (count < 2) continue // a row with one key isn't part of the grid
            if (block.isNotEmpty() && rows[i][0].y - rows[block.last()][0].y > pitch) finish()
            block.add(i)
            keys += count
        }
        finish()
    }

    /**
     * The area of the keypad whose [block] of rows has [keys] keys in [columns], or null when they are too few. A key by
     * itself in its row (the 7 when 8 and 9 don't show, the 0) counts too, but only one: a list below isn't more keys.
     */
    private fun keypadArea(
        rows: List<List<Cell>>, centres: List<List<Double>>, block: List<Int>, keys: Int, columns: List<Double>,
    ): Area? {
        // One fewer here, for the key by itself.
        if (block.size < 2 || keys < (if (columns.size == 2) MIN_KEYS_OF_TWO else MIN_KEYS - 1)) return null
        val top = rows[block.first()][0].y
        val bottom = rows[block.last()][0].y
        val pitch = (bottom - top) / (block.size - 1)
        val step = (columns.last() - columns[0]) / (columns.size - 1)
        val reach = LONER * pitch
        val alone = rows.filterIndexed { i, row ->
            row[0].y >= top - reach && row[0].y <= bottom + reach && matches(centres[i], columns) == 1
        }
        if (keys + min(alone.size, 1) < MIN_KEYS) return null
        val pad = around(cellsIn(block.map { rows[it] }, columns), step / 2, pitch)
        // None when the key stands right on the edge of its column, where the two ways of measuring can differ.
        val loners = cellsIn(alone, columns)
        return if (loners.isEmpty()) pad else pad.with(around(loners, NEAR, NEAR))
    }

    /** How many of [columns] have a centre of [xs] in them; both are sorted. Plain loops: it runs for every row and grid. */
    private fun matches(xs: List<Double>, columns: List<Double>): Int {
        var count = 0
        var i = 0
        for (column in columns) {
            while (i < xs.size && xs[i] < column - NEAR) i++
            if (i < xs.size && xs[i] <= column + NEAR) count++
        }
        return count
    }

    /** The cells of [rows] that stand in one of [columns]. */
    private fun cellsIn(rows: List<List<Cell>>, columns: List<Double>): List<Cell> =
        rows.flatMap { row -> row.filter { c -> columns.any { abs(c.x - it) <= NEAR } } }

    /** Groups [cells] into rows by the height of their centres, top to bottom; each row is sorted left to right. */
    private fun rowsOf(cells: List<Cell>): List<List<Cell>> {
        val rows = ArrayList<ArrayList<Cell>>()
        for (c in cells.sortedBy { it.y }) {
            val row = rows.lastOrNull()
            if (row != null && c.y - row[0].y <= max(NEAR, row[0].h / 4)) row.add(c) else rows.add(arrayListOf(c))
        }
        return rows.map { row -> row.sortedBy { it.x } }
    }

    /** The centres of a sorted row, leaving out one drawn on top of another (a button and its label). */
    private fun columnsOf(row: List<Cell>): List<Double> {
        val xs = ArrayList<Double>()
        for (c in row) if (xs.isEmpty() || c.x - xs.last() > NEAR) xs.add(c.x)
        return xs
    }

    /** The runs of three or more evenly spaced centres in [xs] (the columns a keypad could have). */
    private fun evenRuns(xs: List<Double>): List<List<Double>> {
        val runs = ArrayList<List<Double>>()
        for (i in 0 until xs.size - 2) {
            var low = xs[i + 1] - xs[i]
            var high = low
            var end = i + 1
            while (end + 1 < xs.size) {
                val gap = xs[end + 1] - xs[end]
                if (max(high, gap) > 1.35 * min(low, gap)) break
                low = min(low, gap)
                high = max(high, gap)
                end += 1
            }
            if (end - i >= 2) runs.add(xs.subList(i, end + 1))
        }
        return runs
    }

    /** The rectangle around [cells], grown by [padX] and [padY] a side (so a lone 0 under the 8 is inside). */
    private fun around(cells: List<Cell>, padX: Double, padY: Double) = Area(
        cells.minOf { it.x - it.w / 2 } - padX,
        cells.minOf { it.y - it.h / 2 } - padY,
        cells.maxOf { it.x + it.w / 2 } + padX,
        cells.maxOf { it.y + it.h / 2 } + padY,
    )
}
