/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library.segments

/** A span in seconds. */
data class Span(
    val start: Double,
    val end: Double,
) {
    val length: Double get() = end - start

    fun overlap(other: Span): Double = (minOf(end, other.end) - maxOf(start, other.start)).coerceAtLeast(0.0)
}

/**
 * Audio shared by two episodes, from Chromaprint fingerprints: one fingerprint point = [POINT_SECONDS]. First the
 * matching points give the possible offsets of the episodes against each other, then each is searched for the longest continuous match.
 */
object AudioMatch {
    const val POINT_SECONDS = 0.12384
    private const val MAX_BITS = 6
    private const val MAX_GAP = 28
    private const val SHIFTS = 12
    private const val MAX_SAME = 20

    /** Intro and credits: a shorter match is usually chance (silence, a shared sound effect), a longer one is no longer an intro. */
    private val LENGTH = 10.0..180.0
    private const val AGREEMENT = 0.5

    /** The longest shared span in the first fingerprint, or null. */
    fun common(
        a: IntArray,
        b: IntArray,
    ): Span? {
        val positions = HashMap<Int, MutableList<Int>>()
        b.forEachIndexed { i, v -> positions.getOrPut(v) { mutableListOf() }.let { if (it.size < MAX_SAME) it += i } }
        val shifts = HashMap<Int, Int>()
        a.forEachIndexed { i, v -> positions[v]?.forEach { shifts.merge(i - it, 1, Int::plus) } }
        return shifts.entries
            .sortedByDescending { it.value }
            .take(SHIFTS)
            .mapNotNull { longest(a, b, it.key) }
            .maxByOrNull { it.last - it.first }
            ?.let { Span(it.first * POINT_SECONDS, (it.last + 1) * POINT_SECONDS) }
    }

    /** The longest match at the given offset; short gaps (dubbing over music, a different transition) do not break it. */
    private fun longest(
        a: IntArray,
        b: IntArray,
        shift: Int,
    ): IntRange? {
        var best: IntRange? = null
        var start = -1
        var last = 0
        for (i in maxOf(0, shift) until minOf(a.size, b.size + shift)) {
            if (Integer.bitCount(a[i] xor b[i - shift]) > MAX_BITS) continue
            if (start < 0 || i - last > MAX_GAP) start = i
            last = i
            if (best == null || last - start > best.last - best.first) best = start..last
        }
        return best
    }

    /**
     * An episode span from comparisons with several episodes: the longest match of usable length confirmed by one more episode.
     * When there is only one episode to compare ([compared] = 1), its match is enough.
     */
    fun agreed(
        matches: List<Span>,
        compared: Int,
    ): Span? {
        val usable = matches.filter { it.length in LENGTH }.sortedByDescending { it.length }
        return usable.firstOrNull { s ->
            compared == 1 || usable.any { it !== s && it.overlap(s) >= AGREEMENT * s.length }
        }
    }
}
