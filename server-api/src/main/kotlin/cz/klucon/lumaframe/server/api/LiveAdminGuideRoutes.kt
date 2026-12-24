/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.storage.StationGuide
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable
import java.time.Instant

/** A guide source channel for manual selection: ID, name, source order and the programme currently on. */
@Serializable
data class LiveGuideChannelResponse(
    val id: String,
    val name: String,
    val source: Int,
    val now: String?,
)

/** The channel guide: `auto` (EPG ID from the playlist), `manual` with [guideId], or `none`. */
@Serializable
data class LiveStationGuideRequest(
    val mode: String,
    val guideId: String? = null,
)

/** The channel guide in the admin: mode, selected channel and the programme currently on. */
@Serializable
data class LiveStationGuideResponse(
    val id: Long,
    val mode: String,
    val guideId: String?,
    val now: String?,
)

/**
 * Manual channel guide and reset to the default state (manual assignment instead of automatic matching;
 * Reset for a channel and for the whole live TV).
 */
internal fun Route.liveAdminGuideRoutes(
    live: LiveTvContext,
    auth: AuthService,
) {
    get("/api/v1/admin/live/guide-channels") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val q =
            call.request.queryParameters["q"]
                .orEmpty()
                .trim()
                .take(MAX_QUERY)
        val limit =
            call.request.queryParameters["limit"]
                ?.toIntOrNull()
                ?.coerceIn(1, MAX_RESULTS) ?: DEFAULT_RESULTS
        call.respond(
            live.guide.channels
                .search(q, limit)
                .map { LiveGuideChannelResponse(it.id, it.name, it.source, it.now) },
        )
    }
    get("/api/v1/admin/live/station-guides") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(stationGuides(live))
    }
    put("/api/v1/admin/live/stations/{id}/guide") {
        auth.requireAdmin(call) ?: return@put
        val body = call.receiveOrNull<LiveStationGuideRequest>() ?: return@put
        call.setGuide(live, body)
    }
    post("/api/v1/admin/live/stations/{id}/reset") {
        auth.requireAdmin(call) ?: return@post
        val id = call.parameters["id"]?.toLongOrNull()
        if (id == null) {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The channel does not exist", "station")
        } else {
            live.overrides.reset(listOf(id)).forEach { live.stations.assign(it) }
            call.respond(HttpStatusCode.NoContent)
        }
    }
    post("/api/v1/admin/live/reset") {
        auth.requireAdmin(call) ?: return@post
        live.overrides.reset(null).forEach { live.stations.assign(it) }
        call.respond(HttpStatusCode.NoContent)
    }
}

/** The guide of all channels: mode, selected channel and the programme currently on. */
private fun stationGuides(live: LiveTvContext): List<LiveStationGuideResponse> {
    val stations = live.stations.all(live.service.addons().map { it.id })
    val now = Instant.now()
    val running =
        live.guide.store
            .programmes(stations.flatMap { it.epgIds }.toSet(), now, now.plusSeconds(1))
            .associate { it.epgId to it.title }
    return stations.map { s ->
        LiveStationGuideResponse(s.id, s.station.guideMode, s.station.guideId, s.epgIds.firstNotNullOfOrNull { running[it] })
    }
}

private suspend fun io.ktor.server.application.ApplicationCall.setGuide(
    live: LiveTvContext,
    body: LiveStationGuideRequest,
) {
    val guide =
        when (body.mode) {
            "auto" -> StationGuide.Auto
            "none" -> StationGuide.None
            "manual" ->
                body.guideId
                    ?.trim()
                    ?.take(MAX_ID)
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { StationGuide.Manual(it) }
            else -> null
        }
    val id = parameters["id"]?.toLongOrNull()
    when {
        guide == null -> respondProblem(HttpStatusCode.BadRequest, "invalid", "Invalid guide", "guide")
        id == null ||
            !live.overrides.setGuide(
                id,
                guide,
            ) -> respondProblem(HttpStatusCode.NotFound, "not-found", "The channel does not exist", "station")
        else -> respond(HttpStatusCode.NoContent)
    }
}

private const val MAX_QUERY = 80
private const val MAX_RESULTS = 100
private const val DEFAULT_RESULTS = 40
private const val MAX_ID = 200
