/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.extensions.Identification
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class LocalEpisodeResponse(
    val itemId: Long,
    /** The file name (without the path). */
    val file: String,
    val season: Int?,
    val episode: Int?,
    val episodeEnd: Int?,
    /** The manual assignment; null = by the file. */
    val mappedSeason: Int?,
    val mappedEpisode: Int?,
    val mappedEnd: Int?,
    /** Episode title at the provider (null = no metadata). */
    val providerTitle: String?,
)

@Serializable
data class ProviderSeasonResponse(
    val number: Int,
    val name: String?,
    val episodes: Int,
)

@Serializable
data class SeriesEpisodesResponse(
    val provider: String,
    val providerId: String,
    val local: List<LocalEpisodeResponse>,
    val seasons: List<ProviderSeasonResponse>,
)

@Serializable
data class ProviderEpisodeResponse(
    val number: Int,
    val title: String?,
    val airDate: String?,
)

@Serializable
data class EpisodeMappingRequest(
    val season: Int,
    val episode: Int,
    /** The last episode of the range (a multi-episode file); null = a single episode. */
    val episodeEnd: Int? = null,
)

private fun EpisodeMappingRequest.valid() = season >= 0 && episode >= 0 && (episodeEnd ?: episode) >= episode

/** The Media manager: manual assignment of series episodes to seasons and episodes at the provider. */
internal fun Route.episodeRoutes(
    identification: Identification,
    auth: AuthService,
) {
    get("/api/v1/admin/items/{id}/episodes") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val overview = call.parameters["id"]?.toLongOrNull()?.let { withContext(Dispatchers.IO) { identification.episodes(it) } }
        if (overview == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The series is not matched", "identify")
        call.respond(
            SeriesEpisodesResponse(
                overview.provider,
                overview.providerId,
                overview.local.map {
                    LocalEpisodeResponse(
                        it.itemId,
                        it.path.substringAfterLast('/'),
                        it.season,
                        it.episode,
                        it.episodeEnd,
                        it.mappedSeason,
                        it.mappedEpisode,
                        it.mappedEnd,
                        it.providerTitle,
                    )
                },
                overview.seasons.map { ProviderSeasonResponse(it.number, it.name, it.episodes) },
            ),
        )
    }
    get("/api/v1/admin/items/{id}/episodes/seasons/{season}") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()
        val season = call.parameters["season"]?.toIntOrNull()
        val list = if (id == null || season == null) null else withContext(Dispatchers.IO) { identification.seasonEpisodes(id, season) }
        if (list == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The season does not exist", "identify")
        call.respond(list.map { ProviderEpisodeResponse(it.number, it.title, it.airDate) })
    }
    episodeMappingRoutes(identification, auth)
}

/** Storing and removing a manual episode assignment. */
private fun Route.episodeMappingRoutes(
    identification: Identification,
    auth: AuthService,
) {
    put("/api/v1/admin/items/{id}/episode") {
        auth.requireAdmin(call) ?: return@put
        val id = call.parameters["id"]?.toLongOrNull() ?: return@put call.respond(HttpStatusCode.NotFound)
        val body = call.receiveOrNull<EpisodeMappingRequest>() ?: return@put
        if (!body.valid()) {
            return@put call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Invalid season or episode", "episode")
        }
        val ok = withContext(Dispatchers.IO) { identification.mapEpisode(id, body.season, body.episode, body.episodeEnd) }
        if (ok) {
            call.respond(
                HttpStatusCode.NoContent,
            )
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The item is not a series episode", "episode")
        }
    }
    delete("/api/v1/admin/items/{id}/episode") {
        auth.requireAdmin(call) ?: return@delete
        val id = call.parameters["id"]?.toLongOrNull()
        val ok = id?.let { withContext(Dispatchers.IO) { identification.unmapEpisode(it) } } == true
        if (ok) {
            call.respond(
                HttpStatusCode.NoContent,
            )
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The episode is not assigned manually", "episode")
        }
    }
}
