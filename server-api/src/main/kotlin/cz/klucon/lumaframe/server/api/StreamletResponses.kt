/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.platform.MediaSigner
import kotlinx.serialization.Serializable

// Responses of the layer for the Streamlet module. Field names match Streamlet's mappers (CatalogItem, MovieDetail,
// SeriesDetail, SeriesEpisodes, StreamModel), so the module maps them one to one. Image and stream addresses are
// absolute and signed (MediaSigner) – Streamlet loads them without a token header.

/** A catalog = a library (for a mixed library movies and series separately). */
@Serializable
data class StreamletCatalogue(
    /** "{library}-movie" or "{library}-series" */
    val id: String,
    val title: String,
    /** movie | series */
    val mediaType: String,
)

@Serializable
data class StreamletItem(
    val id: String,
    val title: String,
    val poster: String?,
    val backdrop: String?,
    val year: Int?,
    /** movie | series */
    val mediaType: String,
)

@Serializable
data class StreamletItems(
    val results: List<StreamletItem>,
)

@Serializable
data class StreamletMovie(
    val id: String,
    val title: String,
    val originalTitle: String?,
    val overview: String?,
    val releaseDate: String?,
    /** Minuty. */
    val runtime: Int?,
    val rating: Double?,
    val posterPath: String?,
    val backdropPath: String?,
    val genres: List<String>,
    val actors: List<String>,
    val tmdbId: String?,
    val imdbId: String?,
)

@Serializable
data class StreamletSeason(
    val seasonNumber: Int,
    val name: String,
    val episodeCount: Int,
    val posterPath: String?,
)

@Serializable
data class StreamletSeries(
    val id: String,
    val name: String,
    val originalName: String?,
    val overview: String?,
    val firstAirDate: String?,
    val rating: Double?,
    val posterPath: String?,
    val backdropPath: String?,
    val genres: List<String>,
    val numberOfSeasons: Int,
    val numberOfEpisodes: Int,
    val seasons: List<StreamletSeason>,
    val tmdbId: String?,
    val imdbId: String?,
)

@Serializable
data class StreamletEpisode(
    val id: String,
    val showId: String,
    val seasonNumber: Int,
    val episodeNumber: Int?,
    val name: String,
    val overview: String?,
    val stillPath: String?,
    val runtime: Int?,
)

@Serializable
data class StreamletEpisodes(
    val episodes: List<StreamletEpisode>,
)

/** An item file (version) as a "stream". */
@Serializable
data class StreamletStream(
    val id: String,
    val name: String,
    val title: String,
    /** Size in bytes. */
    val size: Long,
    /** Quality, codecs, duration. */
    val info: String,
    val audioLanguages: List<String>,
    val subtitleLanguages: List<String>,
    /** A signed address for playing the selected file with direct=1. */
    val link: String?,
)

@Serializable
data class StreamletStreams(
    val results: List<StreamletStream>,
)

@Serializable
data class StreamletLink(
    /** A signed address of the file's direct stream (valid for 12 h). */
    val link: String,
)

/** The server item id for a TMDB/IMDb id (translation for watch sync). */
@Serializable
data class StreamletResolved(
    val id: String,
)

/** The Streamlet layer environment: address signing and the server's public address (null = from the Host header). */
class StreamletContext(
    val signer: MediaSigner,
    val publicUrl: String?,
    /** Library and watch sync (null = disabled). */
    val queries: cz.klucon.lumaframe.server.storage.StreamletQueries? = null,
    /** HTTPS of the request; X-Forwarded-Proto applies only from a trusted proxy. */
    val isHttps: (io.ktor.server.application.ApplicationCall) -> Boolean = { it.request.local.scheme == "https" },
)
