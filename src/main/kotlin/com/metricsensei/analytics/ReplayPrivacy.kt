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
import kotlin.math.max
import kotlin.math.min

/** Finds keypads in a wireframe and decides which taps may be kept; see the file comment. */
internal object ReplayPrivacy {
    /** A key is at least this big and at most this big, in points (bigger things are cards or photos). */
    private const val MIN_W = 4.0
    private const val MAX_W = 360.0
    private const val MIN_H = 8.0
    private const val MAX_H = 160.0
    /** Centres this close, in points, are in the same row or column. */
    private const val NEAR = 8.0
    /** Fewest keys that make a keypad: the digits 1 to 9, less one that is made differently (a 1 without letters). */
    private const val MIN_KEYS = 8
    /** This many keys in one row are a row of digits, a letter keyboard or a calendar. */
    private const val LONG_ROW = 7
    /** Rows of one keypad are at most this far apart, in points. */
    private const val MAX_PITCH = 220.0

    /** A rectangle in screen points: left, top, right and bottom. */
    private class Area(val l: Double, val t: Double, val r: Double, val b: Double) {
        /** True when this and [o] share a point. */
        fun touches(o: Area) = l <= o.r && o.l <= r && t <= o.b && o.t <= b

        /** The rectangle around this and [o]. */
        fun with(o: Area) = Area(min(l, o.l), min(t, o.t), max(r, o.r), max(b, o.b))
    }

    /** One possible key: its centre and size. */
    private class Cell(val x: Double, val y: Double, val w: Double, val h: Double)

    /** [nodes] with every keypad replaced by one grey box, on top. The same list when there is none. */
    fun hideKeypads(nodes: List<ReplayNode>): List<ReplayNode> {
        val areas = keypads(nodes)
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
     * cut short, on anything grey, and in an outlined area where the tap meets nothing the outline shows: what is
     * drawn there without saying so could be a keypad.
     */
    fun tapAllowed(screen: ReplaySnapshot, x: Double, y: Double): Boolean =
        screen.whole && tapAllowed(hideKeypads(screen.nodes + screen.unseen), x, y) &&
            screen.outlines.all { o -> !covers(o.area, x, y) || o.nodes.any { covers(it, x, y) } }

    /** True when ([x], [y]) is on [n]. */
    private fun covers(n: ReplayNode, x: Double, y: Double) = x >= n.x && x <= n.x + n.w && y >= n.y && y <= n.y + n.h

    /**
     * True when a tap at ([x], [y]) may be kept, given the screen as it was when the finger went down ([nodes],
     * after [hideKeypads]). False on anything grey: a keypad, a private area, a web view, a map or anything else
     * that can't be read.
     */
    fun tapAllowed(nodes: List<ReplayNode>, x: Double, y: Double): Boolean =
        nodes.none { it.k == "grey" && covers(it, x, y) }

    /** [v] rounded to one decimal place. */
    private fun tenth(v: Double): Double = Math.round(v * 10.0) / 10.0

    /** True when [n]'s centre is in [a] and it isn't something bigger behind it (a card, the background). */
    private fun within(n: ReplayNode, a: Area): Boolean {
        val x = n.x + n.w / 2
        val y = n.y + n.h / 2
        return x >= a.l && x <= a.r && y >= a.t && y <= a.b && n.w * n.h <= (a.r - a.l) * (a.b - a.t)
    }

    /** Every area of [nodes] laid out like a keypad. Only boxes and labels count: a grid of photos isn't one. */
    private fun keypads(nodes: List<ReplayNode>): List<Area> {
        val cells = nodes.filter { (it.k == "box" || it.k == "text") && it.w in MIN_W..MAX_W && it.h in MIN_H..MAX_H }
            .map { Cell(it.x + it.w / 2, it.y + it.h / 2, it.w, it.h) }
        if (cells.size < LONG_ROW) return emptyList()
        val found = ArrayList<Area>()
        for (seed in cells.distinctBy { Math.round(it.w) to Math.round(it.h) }) {
            // Keys share a height; a label's width depends on its digit ("1" is narrower than "8").
            val alike = cells.filter { abs(it.h - seed.h) <= 0.2 * seed.h && it.w >= 0.5 * seed.w && it.w <= 2 * seed.w }
            if (alike.size >= LONG_ROW) found.addAll(keypadsIn(alike))
        }
        return found
    }

    /** The keypads among cells of one size. */
    private fun keypadsIn(cells: List<Cell>): List<Area> {
        val found = ArrayList<Area>()
        val rows = rowsOf(cells)
        for (row in rows) {
            if (columnsOf(row).size >= LONG_ROW) found.add(around(row, NEAR, row.maxOf { it.h }))
        }
        for (template in rows) {
            for (columns in evenRuns(columnsOf(template))) found.addAll(gridsIn(rows, columns))
        }
        return found
    }

    /** The blocks of rows whose cells stand in [columns] and hold enough keys to be a keypad. */
    private fun gridsIn(rows: List<List<Cell>>, columns: List<Double>): List<Area> {
        val found = ArrayList<Area>()
        val block = ArrayList<List<Cell>>()
        var keys = 0
        fun finish() {
            if (block.size >= 2 && keys >= MIN_KEYS) {
                val pitch = (block.last()[0].y - block[0][0].y) / (block.size - 1)
                val step = (columns.last() - columns[0]) / (columns.size - 1)
                found.add(around(block.flatten(), step / 2, pitch))
            }
            block.clear()
            keys = 0
        }
        for (row in rows) {
            val inColumns = row.filter { c -> columns.any { abs(c.x - it) <= NEAR } }
            val count = columnsOf(inColumns).size
            if (count < 2) continue // a lone cell isn't part of the grid
            if (block.isNotEmpty() && row[0].y - block.last()[0].y > MAX_PITCH) finish()
            block.add(inColumns)
            keys += count
        }
        finish()
        return found
    }

    /** Groups [cells] into rows by the height of their centres, top to bottom; each row is sorted left to right. */
    private fun rowsOf(cells: List<Cell>): List<List<Cell>> {
        val rows = ArrayList<ArrayList<Cell>>()
        for (c in cells.sortedBy { it.y }) {
            val row = rows.lastOrNull()
            if (row != null && c.y - row[0].y <= NEAR) row.add(c) else rows.add(arrayListOf(c))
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
