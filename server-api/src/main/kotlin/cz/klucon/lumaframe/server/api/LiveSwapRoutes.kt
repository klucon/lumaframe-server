/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.extensions.live.LiveSwap
import cz.klucon.lumaframe.server.extensions.live.SwapStation
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable

@Serializable
data class LiveSwapStationResponse(
    val id: Long,
    val name: String,
    val number: Int?,
    val hidden: Boolean,
    /** Names of the channel's sources from the given provider. */
    val sources: List<String>,
    /** The provider no longer has the source. */
    val missing: Boolean,
)

@Serializable
data class LiveSwapPairResponse(
    val old: LiveSwapStationResponse,
    val new: LiveSwapStationResponse,
    /** `epg` = the same guide ID, `name` = the same name. */
    val by: String,
)

/** Swapping the provider: add-ons (disabled too) and the overview for the selected pair. */
@Serializable
data class LiveSwapResponse(
    val addons: List<LiveAddonResponse>,
    val pairs: List<LiveSwapPairResponse>,
    val unmatched: List<LiveSwapStationResponse>,
    val unused: List<LiveSwapStationResponse>,
    val done: Int,
)

@Serializable
data class LiveSwapAssignment(
    /** The old provider's channel (stays with all edits). */
    val stationId: Long,
    /** The new provider's channel whose sources move into it. */
    val sourceStationId: Long,
)

@Serializable
data class LiveSwapRequest(
    val from: String,
    val to: String,
    val pairs: List<LiveSwapAssignment>,
)

@Serializable
data class LiveSwapResultResponse(
    val moved: Int,
)

private fun SwapStation.toResponse() =
    LiveSwapStationResponse(
        station.id,
        station.title,
        station.customNumber,
        station.hidden,
        sources
            .map {
                it.name
            }.distinct(),
        sources.all { it.missing },
    )

/** Swapping the provider: an overview of matched and unmatched channels and moving the sources. */
internal fun Route.liveSwapRoutes(
    live: LiveTvContext,
    auth: AuthService,
) {
    get("/api/v1/admin/live/swap") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val addons = live.service.addons(installed = true)
        val from = call.request.queryParameters["from"]?.takeIf { id -> addons.any { it.id == id } }
        val to = call.request.queryParameters["to"]?.takeIf { id -> id != from && addons.any { it.id == id } }
        val swap = if (from != null && to != null) live.stations.swap(from, to) else LiveSwap(emptyList(), emptyList(), emptyList(), 0)
        call.respond(
            LiveSwapResponse(
                addons.map { LiveAddonResponse(it.id, it.name) },
                swap.pairs.map { LiveSwapPairResponse(it.old.toResponse(), it.new.toResponse(), it.by) },
                swap.unmatched.map { it.toResponse() },
                swap.unused.map { it.toResponse() },
                swap.done,
            ),
        )
    }
    post("/api/v1/admin/live/swap") {
        auth.requireAdmin(call) ?: return@post
        val body = call.receiveOrNull<LiveSwapRequest>() ?: return@post
        val swap = live.stations.swap(body.from, body.to)
        val old = (swap.pairs.map { it.old } + swap.unmatched).map { it.station.id }.toSet()
        val new = (swap.pairs.map { it.new } + swap.unused).map { it.station.id }.toSet()
        val valid =
            body.pairs.all { it.stationId in old && it.sourceStationId in new } &&
                body.pairs
                    .map { it.sourceStationId }
                    .toSet()
                    .size == body.pairs.size
        if (!valid || body.pairs.isEmpty()) {
            return@post call.respondProblem(
                HttpStatusCode.BadRequest,
                "invalid",
                "The assignment does not match the overview",
                "pairs",
            )
        }
        body.pairs.forEach { live.stations.store.merge(it.stationId, listOf(it.sourceStationId)) }
        call.respond(LiveSwapResultResponse(body.pairs.size))
    }
}
