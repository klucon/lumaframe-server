/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.storage.StreamletQueries
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.plus
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post

/*
 * The Library and watch sync in Streamlet (documentation streamlet.info/dev, the "library" and "tracking" capabilities):
 * the In progress / Watched / Favourites lists in catalog form and writing progress, watched state and favourites back
 * to the server. Streamlet matches items by TMDB/IMDb id (resolve → item id); what it cannot find, it silently skips.
 */

internal fun Route.streamletLibrary(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
    ctx: StreamletContext,
) {
    val queries = ctx.queries ?: return
    libraryLists(catalog, profiles, auth, ctx, queries)
    resolveRoute(profiles, auth, queries)
    trackRoute(catalog, profiles, auth, queries)
}

/** Library lists: in progress, watched, favourites (in catalog form). */
private fun Route.libraryLists(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
    ctx: StreamletContext,
    queries: StreamletQueries,
) {
    get("/api/v1/streamlet/library/{list}") {
        val session = auth.sessionOf(call) ?: return@get call.unauthorized()
        val visible = profiles.visibleLibraries(session).map { it.id }
        val q = call.request.queryParameters
        val kinds = KINDS[q["type"]] ?: KINDS.values.flatten().toSet()
        val offset = q.int("offset", 0, MAX_OFFSET)
        val limit = q.int("limit", PAGE, PAGE)
        val items =
            when (call.parameters["list"]) {
                "watching" -> queries.userList(session.user.id, session.profileId, visible, false, kinds, offset, limit)
                "watched" -> queries.userList(session.user.id, session.profileId, visible, true, kinds, offset, limit)
                "favorites" ->
                    catalog.favorites
                        ?.items(session.user.id, session.profileId, visible)
                        .orEmpty()
                        .filter { it.kind in kinds }
                        .drop(offset)
                        .take(limit)
                else -> return@get call.notFoundItem()
            }
        call.respond(StreamletItems(items.map { call.item(it, ctx) }))
    }
}

/** Translating a TMDB/IMDb id to a server item id (tracking_resolve_movie / tracking_resolve_show). */
private fun Route.resolveRoute(
    profiles: ProfileService,
    auth: AuthService,
    queries: StreamletQueries,
) {
    get("/api/v1/streamlet/resolve/{kind}") {
        val session = auth.sessionOf(call) ?: return@get call.unauthorized()
        val kinds =
            when (call.parameters["kind"]) {
                "movie" -> KINDS.getValue("movie")
                "show" -> KINDS.getValue("series")
                else -> return@get call.notFoundItem()
            }
        val visible = profiles.visibleLibraries(session).map { it.id }
        val q = call.request.queryParameters
        val id =
            q.known("tmdb")?.let { queries.byExternalId(visible, kinds, "tmdb", it) }
                ?: q.known("imdb")?.let { queries.byExternalId(visible, kinds, "imdb", it) }
                ?: return@get call.notFoundItem()
        call.respond(StreamletResolved(id.toString()))
    }
}

/** Watch sync: progress (scrobble), watched / unwatched, favourites. */
private fun Route.trackRoute(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
    queries: StreamletQueries,
) {
    post("/api/v1/streamlet/track/{what}") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val p = call.trackParams()
        val id = call.trackTarget(catalog, profiles, session, queries, p) ?: return@post call.notFoundItem()
        if (track(catalog, session, call.parameters["what"], id, p)) call.respond(HttpStatusCode.NoContent) else call.notFoundItem()
    }
}

/** Performs the write; false = an unknown write kind or the store is missing. */
private fun track(
    catalog: CatalogContext,
    session: AuthenticatedSession,
    what: String?,
    id: Long,
    p: Parameters,
): Boolean {
    val user = session.user.id
    val profile = session.profileId
    val on = p.known("on") != "0"
    val store = catalog.userData
    return when (what) {
        "progress" -> {
            // Without a position (for example start) there is nothing to store – fine.
            p.known("position")?.toLongOrNull()?.let {
                store?.saveProgress(user, profile, id, it.coerceAtLeast(0), p.known("duration")?.toLongOrNull())
            }
            store != null
        }
        "watched" -> {
            // A series and season: all episodes too
            catalog.random?.episodes(id)?.forEach { store?.setPlayed(user, profile, it, on) }
            store?.setPlayed(user, profile, id, on) != null
        }
        "favorite" -> catalog.favorites?.setItem(user, profile, id, on) != null
        else -> false
    }
}

/** Write parameters: from the URL, possibly from the form (Streamlet sends the body as x-www-form-urlencoded). */
private suspend fun ApplicationCall.trackParams(): Parameters =
    if (request.contentType().match(ContentType.Application.FormUrlEncoded)) {
        request.queryParameters + receiveParameters()
    } else {
        request.queryParameters
    }

/** A parameter value; Streamlet substitutes "null" for an unknown id. */
private fun Parameters.known(key: String): String? = this[key]?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

/** The target item: `item`, or the series `show` + `season` (+ `episode`); only in visible libraries. */
private fun ApplicationCall.trackTarget(
    catalog: CatalogContext,
    profiles: ProfileService,
    session: AuthenticatedSession,
    queries: StreamletQueries,
    p: Parameters,
): Long? {
    val id =
        p.known("item")?.toLongOrNull()
            ?: p.known("show")?.toLongOrNull()?.let { show ->
                val season = p.known("season")?.toIntOrNull() ?: return@let null
                val episode = p.known("episode")?.toIntOrNull()
                val series = catalog.queries.detail(show)?.takeIf { it.yearSeasons() != null }
                if (series != null) catalog.streamletChild(series, season, episode)?.id else queries.child(show, season, episode)
            }
    val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
    return id?.takeIf {
        catalog.queries
            .detail(it)
            ?.summary
            ?.libraryId in visible
    }
}
