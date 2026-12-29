/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.LiveProgramme
import cz.klucon.lumaframe.server.storage.StreamletQueries

/** Season and episode from the guide's episode text ("S2E5", "S02 E05"); other provider texts are not guessed. */
internal fun episodeNumbers(text: String?): Pair<Int, Int>? {
    val m = text?.let { EPISODE.find(it) } ?: return null
    val season = m.groupValues[1].toInt()
    val episode = m.groupValues[2].toInt()
    return (season to episode).takeIf { episode > 0 }
}

private val EPISODE = Regex("""\bS(\d{1,3})\s*E(\d{1,4})\b""", RegexOption.IGNORE_CASE)

/**
 * A live TV programme ↔ an item in the libraries the viewer can see. Exact match only (no fuzzy or
 * language-specific rules): a film by title (and year from the guide, if any), an episode by the series title and the
 * season/episode numbers. An ambiguous title (two items) matches nothing.
 */
class LiveLibraryMatcher(
    private val queries: StreamletQueries,
) {
    fun match(
        libraryIds: Collection<Long>,
        programme: LiveProgramme,
    ): Long? {
        val numbers = episodeNumbers(programme.episode)
        return when {
            libraryIds.isEmpty() || programme.title.isBlank() -> null
            numbers != null ->
                queries
                    .idsByTitle(libraryIds, listOf("series"), programme.title, null, 2)
                    .singleOrNull()
                    ?.let { queries.child(it, numbers.first, numbers.second) }
            // An episode text that is not "SxEy" is not guessed.
            programme.episode != null -> null
            else -> queries.idsByTitle(libraryIds, listOf("movie"), programme.title, programme.year, 2).singleOrNull()
        }
    }
}
