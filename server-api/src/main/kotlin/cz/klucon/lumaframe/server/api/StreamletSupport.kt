/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.platform.MediaSigner
import cz.klucon.lumaframe.server.storage.ItemDetail
import cz.klucon.lumaframe.server.storage.ItemSummary
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header

// Helper functions of the Streamlet layer: signatures, addresses, converting the item summary.

internal fun ApplicationCall.signed(
    signer: MediaSigner,
    resource: String,
): Boolean {
    val exp = parameters["exp"]?.toLongOrNull() ?: return false
    return signer.verify(resource, exp, parameters["sig"].orEmpty())
}

/** A movie / episode / video to play; for a series the episode by season and number. */
internal fun playableOf(
    item: ItemDetail,
    season: Int?,
    episode: Int?,
    catalog: CatalogContext,
): ItemDetail? =
    when {
        item.files.isNotEmpty() -> item
        item.summary.kind == "series" && season != null && episode != null && item.yearSeasons() != null ->
            catalog.streamletChild(item, season, episode)?.let { catalog.queries.detail(it.id) }
        item.summary.kind == "series" && season != null && episode != null ->
            item.children
                .filter { it.kind == "season" && it.season == season }
                .flatMap {
                    catalog.queries
                        .detail(it.id)
                        ?.children
                        .orEmpty()
                }.plus(item.children.filter { it.kind == "episode" && it.season == season })
                .firstOrNull { it.episode == episode }
                ?.let { catalog.queries.detail(it.id) }
        else -> null
    }

internal suspend fun ApplicationCall.visibleDetail(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
): ItemDetail? {
    val visible = visibleLibraries(auth, profiles) ?: return null
    val detail = parameters["id"]?.toLongOrNull()?.let { catalog.queries.detail(it) }?.takeIf { it.summary.libraryId in visible }
    if (detail == null) notFoundItem()
    return detail
}

/** The server's public address: from the configuration, otherwise from headers (the proxy passes Host and X-Forwarded-Proto). */
internal fun ApplicationCall.base(ctx: StreamletContext): String =
    ctx.publicUrl?.trimEnd('/')
        ?: "${if (ctx.isHttps(this)) "https" else "http"}://${request.header(HttpHeaders.Host) ?: "localhost"}"

internal fun ApplicationCall.streamLink(
    ctx: StreamletContext,
    file: Long,
): String = "${base(ctx)}/api/v1/s/${ctx.signer.path("files/$file", STREAM_SECONDS)}/files/$file"

internal fun ApplicationCall.image(
    ctx: StreamletContext,
    id: Long,
    kind: String,
    width: Int,
): String = "${base(ctx)}/api/v1/s/${ctx.signer.path("images/$id/$kind", IMAGE_SECONDS)}/images/$id/$kind?width=$width"

internal fun ApplicationCall.item(
    s: ItemSummary,
    ctx: StreamletContext,
) = StreamletItem(
    s.id.toString(),
    s.title,
    s.image?.let { image(ctx, s.id, it, POSTER_WIDTH) },
    s.backdrop?.let { image(ctx, s.id, it, BACKDROP_WIDTH) },
    s.year,
    if (s.kind == "series") "series" else "movie",
)

internal suspend fun ApplicationCall.unauthorized() = respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")

internal suspend fun ApplicationCall.notFoundItem() =
    respondProblem(HttpStatusCode.NotFound, "not-found", "The item does not exist", "item")

internal fun io.ktor.http.Parameters.int(
    key: String,
    default: Int,
    max: Int,
) = this[key]?.toIntOrNull()?.coerceIn(0, max) ?: default

/** Library type → Streamlet catalog types. */
internal val MEDIA =
    mapOf(
        LibraryType.MOVIES to listOf("movie"),
        LibraryType.SHOWS to listOf("series"),
        LibraryType.MIXED to listOf("movie", "series"),
        LibraryType.VIDEOS to listOf("movie"),
        LibraryType.MUSIC_VIDEOS to listOf("movie"),
    )
internal val KINDS = mapOf("movie" to setOf("movie", "video"), "series" to setOf("series"))
internal const val PAGE = 50
internal const val MAX_OFFSET = 1_000_000
internal const val POSTER_WIDTH = 480
internal const val BACKDROP_WIDTH = 1280
internal const val IMAGE_SECONDS = 7L * 24 * 3600
internal const val STREAM_SECONDS = 12L * 3600
