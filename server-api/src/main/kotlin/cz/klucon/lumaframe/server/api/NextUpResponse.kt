/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.storage.NextEpisode
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable

/** The next episode of a series. */
@Serializable
data class NextUpResponse(
    val item: ItemSummaryResponse,
    val seriesId: Long,
    val seriesTitle: String,
    /** An episode in progress: the position to resume from; 0 = from the start. */
    val positionMs: Long,
)

/**
 * Next up: without `series` the Next up row on Home (followed series, episodes in progress are skipped);
 * with `series` what to play for the given series (in progress, next, otherwise the first episode). Only visible libraries.
 */
internal fun Route.nextUpRoute(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/next-up") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
        val queries = catalog.nextUp ?: return@get call.respond(emptyList<NextUpResponse>())
        val series = call.request.queryParameters["series"]?.toLongOrNull()
        val limit =
            call.request.queryParameters["limit"]
                ?.toIntOrNull()
                ?.coerceIn(1, MAX_NEXT_UP) ?: DEFAULT_NEXT_UP
        val result =
            when {
                visible.isEmpty() -> emptyList()
                series != null -> listOfNotNull(queries.forSeries(session.user.id, session.profileId, series))
                else -> queries.nextUp(session.user.id, session.profileId, visible, limit)
            }
        call.respond(result.filter { it.episode.libraryId in visible }.map { it.toResponse() })
    }
}

private fun NextEpisode.toResponse() = NextUpResponse(episode.toResponse(), seriesId, seriesTitle, positionMs)

private const val DEFAULT_NEXT_UP = 20
private const val MAX_NEXT_UP = 50
