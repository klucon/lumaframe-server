/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

/** Episodes in a season folder named without `SxxEyy` (Bakaláři, 30 případů majora Zemana, Arabela). */
object EpisodeNames {
    private val NUMBERED_EPISODE = Regex("(?i)^(?:e|ep\\.?|díl|dil|epizoda)?\\s*(\\d{1,3})(?![0-9])(?:\\s*[-.)_:]\\s*|\\s+|$)(.*)$")
    private val TAGGED_EPISODE = Regex("(?i)(?<![\\p{L}0-9])(?:e|ep|díl ?)(\\d{1,3})(?![0-9])")
    private val MORE_EPISODES = Regex("(?i)\\+\\s*E(\\d{1,3})(?![0-9])")
    private val EPISODE_TOKEN = Regex("(?i)(?<![\\p{L}0-9])(?:(?:S(?:\\d{1,2}|\\d{4}))?E\\d{1,4}|\\d{1,2}x\\d{1,3})(?![0-9])\\s*-?")
    private val EMPTY_BRACKETS = Regex("[(\\[]\\s*[)\\]]")
    private val SPACES = Regex("\\s{2,}")

    /**
     * An episode in a season folder without `SxxEyy` – a number at the start of the name (`27 Rukojmí v Bella Vista`,
     * `E01 - Manželská hra`, `Díl 3`): the episode number and the rest as the title. Several episodes in a file
     * `E22 Sázka + E23 Karty + E24 Pokuta` → episodes 22–24 (consecutive only). A year (4 digits) is not an episode.
     */
    fun parseNumberedEpisode(
        name: String,
        season: Int,
    ): ParsedEpisode? {
        val match = NUMBERED_EPISODE.find(name.trim())
        val number =
            match
                ?.groupValues
                ?.get(1)
                ?.toInt()
                ?.takeIf { it > 0 }
        return number?.let { numbered(season, it, match.groupValues[2]) }
    }

    /** An episode in a season folder with a number anywhere in the name: `Rumburak letí na Pultanelu (E03)`. */
    fun parseTaggedEpisode(
        name: String,
        season: Int,
    ): ParsedEpisode? {
        val match = TAGGED_EPISODE.find(name)
        val number =
            match
                ?.groupValues
                ?.get(1)
                ?.toInt()
                ?.takeIf { it > 0 }
        return number?.let { numbered(season, it, name.removeRange(match.range)) }
    }

    private fun numbered(
        season: Int,
        number: Int,
        rest: String,
    ): ParsedEpisode {
        val more = MORE_EPISODES.findAll(rest).map { it.groupValues[1].toInt() }.toList()
        val end =
            (listOf(number) + more)
                .zipWithNext()
                .takeWhile { (a, b) -> b == a + 1 }
                .lastOrNull()
                ?.second
        val title =
            MediaNames
                .readable(rest.replace(EPISODE_TOKEN, " ").replace(EMPTY_BRACKETS, " "))
                .replace(SPACES, " ")
                .trim(' ', '-', '+')
                .trim()
                .ifEmpty { null }
        return ParsedEpisode(season, number, end, title)
    }

    /** Episode of a file in the season folder [season] (null = outside a season folder): number at the start, `SxxEyy`, or `(E03)`. */
    fun place(
        name: String,
        season: Int?,
    ): ParsedEpisode? =
        season?.let { parseNumberedEpisode(name, it) }
            ?: MediaNames.parseEpisode(name)
            ?: season?.let { parseTaggedEpisode(name, it) }
}
