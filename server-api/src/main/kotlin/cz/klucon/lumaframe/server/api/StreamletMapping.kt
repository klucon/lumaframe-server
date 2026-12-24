/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.ItemDetail
import cz.klucon.lumaframe.server.storage.ItemFile
import cz.klucon.lumaframe.server.storage.ItemSummary
import io.ktor.server.application.ApplicationCall
import java.util.Locale

// Converting the catalog to the Streamlet module shape.

private const val MS_PER_MINUTE = 60_000L
private const val GIB = 1024.0 * 1024 * 1024

private fun ItemDetail.rating(): Double? = fields["rating"]?.json?.trim('"')?.toDoubleOrNull()

private fun ItemDetail.runtime(): Int? =
    files.firstNotNullOfOrNull { f -> f.mediaInfo?.let(::mediaInfo)?.durationMs }?.let {
        (
            it /
                MS_PER_MINUTE
        ).toInt()
    }

private fun ApplicationCall.detailImage(
    d: ItemDetail,
    ctx: StreamletContext,
    kinds: List<String>,
    width: Int,
): String? = kinds.firstOrNull { it in d.images }?.let { image(ctx, d.summary.id, it, width) }

internal fun ApplicationCall.movie(
    d: ItemDetail,
    ctx: StreamletContext,
) = StreamletMovie(
    id = d.summary.id.toString(),
    title = d.summary.title,
    originalTitle = d.originalTitle,
    overview = d.plot,
    releaseDate = d.summary.year?.toString(),
    runtime = d.runtime(),
    rating = d.rating(),
    posterPath = detailImage(d, ctx, listOf("poster", "thumb"), POSTER_WIDTH),
    backdropPath = detailImage(d, ctx, listOf("fanart", "landscape"), BACKDROP_WIDTH),
    genres = d.genres.values.toList(),
    actors = d.people.filter { it.kind == "actor" }.map { it.name },
    tmdbId = d.ids["tmdb"],
    imdbId = d.ids["imdb"],
)

internal fun ApplicationCall.series(
    d: ItemDetail,
    ctx: StreamletContext,
): StreamletSeries {
    // Seasons by year (YouTube): ordinal number 1…N, title = year
    val years = d.yearSeasons()
    val seasons =
        years?.mapIndexed { i, s ->
            StreamletSeason(i + 1, "${s.season}", s.episodeCount ?: 0, s.image?.let { image(ctx, s.id, it, POSTER_WIDTH) })
        } ?: d.children.filter { it.kind == "season" }.map { s ->
            StreamletSeason(
                s.season ?: 0,
                if (s.season ==
                    0
                ) {
                    "Speciály"
                } else {
                    "Řada ${s.season}"
                },
                s.episodeCount ?: 0,
                s.image?.let { image(ctx, s.id, it, POSTER_WIDTH) },
            )
        }
    val loose = d.children.count { it.kind == "episode" }
    return StreamletSeries(
        id = d.summary.id.toString(),
        name = d.summary.title,
        originalName = d.originalTitle,
        overview = d.plot,
        firstAirDate = d.summary.year?.toString(),
        rating = d.rating(),
        posterPath = detailImage(d, ctx, listOf("poster", "thumb"), POSTER_WIDTH),
        backdropPath = detailImage(d, ctx, listOf("fanart", "landscape"), BACKDROP_WIDTH),
        genres = d.genres.values.toList(),
        numberOfSeasons = seasons.size,
        numberOfEpisodes = seasons.sumOf { it.episodeCount } + loose,
        seasons = seasons,
        tmdbId = d.ids["tmdb"],
        imdbId = d.ids["imdb"],
    )
}

internal fun ApplicationCall.episode(
    e: ItemSummary,
    seriesId: Long,
    season: Int,
    ctx: StreamletContext,
) = StreamletEpisode(
    id = e.id.toString(),
    showId = seriesId.toString(),
    seasonNumber = e.season ?: season,
    episodeNumber = e.episode,
    name = e.title,
    overview = e.plot,
    stillPath = e.image?.let { image(ctx, e.id, it, BACKDROP_WIDTH) },
    runtime = e.durationMs?.let { (it / MS_PER_MINUTE).toInt() },
)

/** A file as a stream: quality, codecs and size in the description, audio and subtitle languages. */
internal fun stream(
    f: ItemFile,
    several: Boolean,
    link: String?,
): StreamletStream {
    val info = f.mediaInfo?.let(::mediaInfo)
    val video = info?.video
    val quality =
        video?.width?.let { w ->
            listOfNotNull(QUALITY.entries.firstOrNull { w >= it.key }?.value, video.hdr.takeIf { it != "SDR" }).joinToString(" ")
        }
    val label =
        listOfNotNull(
            f.version,
            if (several &&
                f.part > 1
            ) {
                "část ${f.part}"
            } else {
                null
            },
            quality,
        ).joinToString(" · ").ifEmpty { f.name }
    val details =
        listOfNotNull(
            video?.codec?.uppercase(Locale.ROOT),
            info
                ?.audio
                ?.firstOrNull()
                ?.codec
                ?.uppercase(Locale.ROOT),
            info?.durationMs?.let { "${it / MS_PER_MINUTE} min" },
            "%.1f GB".format(Locale.ROOT, f.sizeBytes / GIB),
        )
    return StreamletStream(
        id = f.id.toString(),
        link = link,
        name = label,
        title = f.name,
        size = f.sizeBytes,
        info = details.joinToString(" · "),
        audioLanguages =
            info
                ?.audio
                ?.mapNotNull { it.language }
                ?.distinct()
                .orEmpty(),
        subtitleLanguages =
            info
                ?.subtitles
                ?.mapNotNull { it.language }
                ?.distinct()
                .orEmpty(),
    )
}

/** Picture width → quality badge (from the highest). */
private val QUALITY = linkedMapOf(7000 to "8K", 3200 to "4K", 1800 to "FHD", 1200 to "HD", 0 to "SD")
