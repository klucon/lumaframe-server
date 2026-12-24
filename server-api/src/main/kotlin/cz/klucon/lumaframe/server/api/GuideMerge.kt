/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.LiveProgramme
import java.time.Duration

/**
 * A channel's guide from sources in order: the first source wins, gaps longer than [MIN_GAP] are filled by further sources
 * (for example ČT :D during the day from one source, ČT art in the evening from another). Shorter gaps are not filled – different
 * providers often have slightly shifted times and programmes would be duplicated. A programme longer than [FILLER] is filler (XMLTV
 * stretches the last programme over the night when the channel is off air): programmes of a further source may cover it and it is
 * shortened to the start of the first of them.
 */
internal fun mergeGuides(sources: List<List<LiveProgramme>>): List<LiveProgramme> {
    val chosen = mutableListOf<LiveProgramme>()
    for (list in sources) {
        val hard = chosen.filter { !it.filler() }.sortedBy { it.start }
        chosen += list.filter { p -> fitsGap(p, hard) && (!p.filler() || chosen.none { it.overlaps(p) }) }
    }
    return trimFillers(chosen.sortedBy { it.start })
}

/** The programme does not overlap the real guide and falls into a gap of at least [MIN_GAP] (a gap at the edge is unlimited). */
private fun fitsGap(
    p: LiveProgramme,
    hard: List<LiveProgramme>,
): Boolean {
    if (hard.any { it.overlaps(p) }) return false
    val before = hard.lastOrNull { it.stop <= p.start }?.stop
    val after = hard.firstOrNull { it.start >= p.stop }?.start
    return before == null || after == null || Duration.between(before, after) >= MIN_GAP
}

/** Filler is shortened to the start of the next programme; filler inside a real programme disappears. */
private fun trimFillers(sorted: List<LiveProgramme>): List<LiveProgramme> =
    sorted.mapIndexedNotNull { i, p ->
        if (!p.filler()) {
            p
        } else {
            val next = sorted.drop(i + 1).firstOrNull { it.start > p.start && it.start < p.stop }?.start
            val trimmed = if (next != null) p.copy(stop = next) else p
            val covered = sorted.any { o -> o !== p && !o.filler() && o.start <= p.start && o.stop > p.start }
            trimmed.takeIf { it.stop > it.start && !covered }
        }
    }

private fun LiveProgramme.overlaps(other: LiveProgramme) = start < other.stop && other.start < stop

private fun LiveProgramme.filler() = Duration.between(start, stop) > FILLER

private val MIN_GAP = Duration.ofMinutes(30)
private val FILLER = Duration.ofHours(5)
