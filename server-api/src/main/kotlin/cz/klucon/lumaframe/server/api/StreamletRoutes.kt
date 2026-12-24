/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.platform.MediaSigner
import io.ktor.http.HttpHeaders
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import java.io.File

/**
 * The layer for the Streamlet module: catalogs from libraries, search, details, seasons, episodes and streams in the shape
 * Streamlet maps without changes. Sign-in is a regular token (`/api/v1/auth/token`, also by form) in a header;
 * images and video lead to signed addresses `/api/v1/s/…`, because Streamlet loads them without a header.
 */
internal fun Route.streamletRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
    ctx: StreamletContext,
) {
    get("/api/v1/streamlet/catalogues") {
        val session = auth.sessionOf(call) ?: return@get call.unauthorized()
        call.respond(
            profiles.visibleLibraries(session).flatMap { lib ->
                MEDIA[lib.type].orEmpty().map { StreamletCatalogue("${lib.id}-$it", lib.name, it) }
            },
        )
    }
    get("/api/v1/streamlet/catalogues/{list}") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val (library, media) =
            call.parameters["list"].orEmpty().split('-', limit = 2).let {
                it.getOrNull(0)?.toLongOrNull() to
                    it.getOrNull(1)
            }
        val kinds = KINDS[media]
        if (library == null || kinds == null || library !in visible) return@get call.notFoundItem()
        val q = call.request.queryParameters
        val items = catalog.queries.offsetPage(library, kinds, q.int("offset", 0, MAX_OFFSET), q.int("limit", PAGE, PAGE))
        call.respond(StreamletItems(items.map { call.item(it, ctx) }))
    }
    get("/api/v1/streamlet/search") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val q = call.request.queryParameters
        val kinds = KINDS[q["type"]] ?: KINDS.values.flatten().toSet()
        val text = q["q"]?.trim().orEmpty()
        val found =
            if (text.length < 2) {
                emptyList()
            } else {
                catalog.search
                    ?.search(visible, text, PAGE)
                    ?.items
                    .orEmpty()
            }
        call.respond(StreamletItems(found.filter { it.kind in kinds }.map { call.item(it, ctx) }))
    }
    streamletDetails(catalog, profiles, auth, ctx)
    streamletStreams(catalog, profiles, auth, ctx)
    signedMedia(catalog, ctx.signer)
    streamletLibrary(catalog, profiles, auth, ctx)
}

/** The detail of a movie, a series and the episodes of a season. */
private fun Route.streamletDetails(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
    ctx: StreamletContext,
) {
    get("/api/v1/streamlet/movies/{id}") {
        val detail = call.visibleDetail(catalog, profiles, auth) ?: return@get
        call.respond(call.movie(detail, ctx))
    }
    get("/api/v1/streamlet/series/{id}") {
        val detail = call.visibleDetail(catalog, profiles, auth) ?: return@get
        call.respond(call.series(detail, ctx))
    }
    get("/api/v1/streamlet/series/{id}/seasons/{season}") {
        val detail = call.visibleDetail(catalog, profiles, auth) ?: return@get
        val number = call.parameters["season"]?.toIntOrNull()
        if (number != null && detail.yearSeasons() != null) {
            val ordered = catalog.streamletChild(detail, number, null)?.let { catalog.orderedEpisodes(it) }.orEmpty()
            val mapped =
                ordered.mapIndexed { i, e ->
                    call.episode(e, detail.summary.id, number, ctx).copy(seasonNumber = number, episodeNumber = i + 1)
                }
            return@get call.respond(StreamletEpisodes(mapped))
        }
        val season = detail.children.firstOrNull { it.kind == "season" && it.season == number }
        val episodes = (
            season?.let { catalog.queries.detail(it.id)?.children }
                ?: detail.children.filter { it.kind == "episode" && it.season == number }
        )
        call.respond(StreamletEpisodes(episodes.map { call.episode(it, detail.summary.id, number ?: 0, ctx) }))
    }
}

/** Item streams (files) and a signed playback link. */
private fun Route.streamletStreams(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
    ctx: StreamletContext,
) {
    get("/api/v1/streamlet/streams") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val q = call.request.queryParameters
        // The item's own id, or a TMDB/IMDb id (stream_search_external – Streamlet routes Library items through TMDB).
        val itemId = q["id"]?.toLongOrNull() ?: externalItem(ctx, visible, q)
        val item = itemId?.let { catalog.queries.detail(it) }?.takeIf { it.summary.libraryId in visible }
        // A series + season and episode number (Streamlet may pass the series id for an episode), else a movie / episode / video directly.
        val season = q["season"]?.toIntOrNull()
        val episode = q["episode"]?.toIntOrNull()
        val playable = item?.let { playableOf(it, season, episode, catalog) }
        if (playable == null || playable.summary.libraryId !in visible) return@get call.notFoundItem()
        val direct = q["direct"] == "1"
        if (direct) call.response.header(HttpHeaders.CacheControl, "private, no-store")
        val streams =
            playable.files
                .map { file ->
                    val link = if (direct) call.streamLink(ctx, file.id) else null
                    stream(file, playable.files.size > 1, link)
                }.map { it.positional(item, season, episode) }
        call.respond(StreamletStreams(streams))
    }
    get("/api/v1/streamlet/link/{file}") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val file = call.parameters["file"]?.toLongOrNull()
        val ok = file?.let { catalog.queries.filePath(it) }?.first in visible
        if (file == null || !ok) return@get call.notFoundItem()
        call.respond(StreamletLink(call.streamLink(ctx, file)))
    }
}

/** Signed images and files – without sign-in, the signature is valid only for the given item and time. */
private fun Route.signedMedia(
    catalog: CatalogContext,
    signer: MediaSigner,
) {
    get("/api/v1/s/{exp}/{sig}/images/{id}/{kind}") {
        val id = call.parameters["id"]?.toLongOrNull()
        val kind = call.parameters["kind"].orEmpty()
        if (id == null || !call.signed(signer, "images/$id/$kind")) return@get call.notFoundItem()
        val path =
            catalog.queries
                .imagePath(id, kind)
                ?.second
                ?.takeIf { catalog.images.serveStored(it, null) != null }
                ?: catalog.remoteImages?.path(id, kind)?.second
        val image =
            path?.let { catalog.images.serveStored(it, call.request.queryParameters["width"]?.toIntOrNull()) }
                ?: return@get call.notFoundItem()
        call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
        call.respond(
            LocalFileContent(
                image.path.toFile(),
                io.ktor.http.ContentType
                    .parse(image.contentType),
            ),
        )
    }
    get("/api/v1/s/{exp}/{sig}/files/{id}") {
        val id = call.parameters["id"]?.toLongOrNull()
        if (id == null || !call.signed(signer, "files/$id")) return@get call.notFoundItem()
        val file =
            catalog.queries
                .filePath(id)
                ?.second
                ?.let(::File)
                ?.takeIf { it.isFile } ?: return@get call.notFoundItem()
        call.response.header(HttpHeaders.CacheControl, "private, no-transform")
        call.respond(LocalFileContent(file, videoType(file.name)))
    }
}

/** An item by TMDB/IMDb id (`tmdb`, `imdb`, `type` = movie | series); "null" = an unknown id. */
private fun externalItem(
    ctx: StreamletContext,
    visible: Collection<Long>,
    q: io.ktor.http.Parameters,
): Long? {
    val queries = ctx.queries
    // Without `type` (Streamlet has a single stream search for movies and series): with a season a series, otherwise both.
    val kinds =
        KINDS[q["type"]]
            ?: if (q["season"]?.toIntOrNull() != null) KINDS.getValue("series") else KINDS.values.flatten().toSet()

    fun known(key: String) = q[key]?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
    return if (queries == null) {
        null
    } else {
        known("tmdb")?.let { queries.byExternalId(visible, kinds, "tmdb", it) }
            ?: known("imdb")?.let { queries.byExternalId(visible, kinds, "imdb", it) }
            // Without a TMDB/IMDb id by title, which Streamlet may extend with the season and episode number for an episode.
            ?: known("title")?.let { title ->
                val year = known("year")?.toIntOrNull()
                queries.byTitle(visible, kinds, title, year)
                    ?: seriesTitle(title, q["season"]?.toIntOrNull(), q["episode"]?.toIntOrNull())
                        ?.let { queries.byTitle(visible, kinds, it, year) }
            }
    }
}

private val STREAMLET_EPISODE_SUFFIX = Regex("""\s+S(\d+)E(\d+)$""", RegexOption.IGNORE_CASE)

private fun seriesTitle(
    title: String,
    season: Int?,
    episode: Int?,
): String? {
    val suffix = STREAMLET_EPISODE_SUFFIX.find(title) ?: return null
    val (suffixSeason, suffixEpisode) = suffix.destructured
    return title.substring(0, suffix.range.first).takeIf {
        season != null &&
            episode != null &&
            suffixSeason.toIntOrNull() == season &&
            suffixEpisode.toIntOrNull() == episode &&
            it.isNotBlank()
    }
}
