/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.library.MediaNames
import cz.klucon.lumaframe.server.storage.ItemDetail
import cz.klucon.lumaframe.server.storage.ItemSummary

/**
 * Series seasons by year (a YouTube channel: `Season 2021`), otherwise null. Streamlet takes only the season count from the detail
 * and asks for seasons 1…N and episodes by number – for such a series seasons and episodes are therefore numbered by order (several
 * videos from the same day have the same episode number in the library).
 */
internal fun ItemDetail.yearSeasons(): List<ItemSummary>? =
    children
        .filter { it.kind == "season" }
        .sortedBy { it.season }
        .takeIf { seasons -> seasons.any { MediaNames.isYearSeason(it.season) } }

/** Season episodes in the order in which Streamlet numbers them. */
internal fun CatalogContext.orderedEpisodes(season: ItemSummary): List<ItemSummary> =
    queries
        .detail(season.id)
        ?.children
        .orEmpty()
        .filter { it.kind == "episode" }
        .sortedWith(compareBy({ it.episode }, { it.id }))

/** A season (without [episode]) or an episode of a series with seasons by year, by ordinal numbers from Streamlet. */
internal fun CatalogContext.streamletChild(
    series: ItemDetail,
    season: Int,
    episode: Int?,
): ItemSummary? {
    val chosen = series.yearSeasons()?.getOrNull(season - 1)
    return if (chosen == null || episode == null) chosen else orderedEpisodes(chosen).getOrNull(episode - 1)
}

private val YEAR_EPISODE_TOKEN = Regex("""\s*-?\s*S\d{4}E\d{1,4}\s*-?\s*""", RegexOption.IGNORE_CASE)

/**
 * The stream name of an episode of a season by year: Streamlet matches a stream with an episode by `SxxEyy` in the name
 * (at most 2 season digits), so the year tag (`S2021E0119`) is replaced by an ordinal one (`S01E01`).
 */
internal fun yearEpisodeTitle(
    fileName: String,
    season: Int,
    episode: Int,
): String = "S%02dE%02d - ".format(season, episode) + fileName.replace(YEAR_EPISODE_TOKEN, " - ").trim(' ', '-')

/** The episode stream of a channel with seasons by year gets a tag in its name by the order in which Streamlet knows the episode. */
internal fun StreamletStream.positional(
    requested: ItemDetail,
    season: Int?,
    episode: Int?,
): StreamletStream =
    if (season != null && episode != null && requested.isYearSeries()) {
        copy(title = yearEpisodeTitle(title, season, episode))
    } else {
        this
    }

private fun ItemDetail.isYearSeries(): Boolean = summary.kind == "series" && yearSeasons() != null
