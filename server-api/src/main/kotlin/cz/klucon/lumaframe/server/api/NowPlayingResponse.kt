/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable

/** Playback running right now for the Dashboard. */
@Serializable
data class NowPlayingResponse(
    val user: String,
    val profile: String?,
    val device: String?,
    val item: ItemSummaryResponse,
    /** The series title for an episode; null = not an episode. */
    val seriesTitle: String?,
    val positionMs: Long,
    val durationMs: Long?,
    /** direct | remux | transcode */
    val method: String,
    /** Transcoding runs on the GPU. */
    val hardware: Boolean,
    val updatedAt: String,
)

/** Transcoding state for the Transcoding page. */
@Serializable
data class TranscodingResponse(
    val available: Boolean,
    /** Uzel grafiky (VAAPI), null = procesor. */
    val hardwareDevice: String?,
    val maxSessions: Int,
    val activeSessions: Int,
)

/** The number of titles and live streams playing right now, for deployment. */
@Serializable
data class SystemActivityResponse(
    val playing: Int,
    val live: Int,
)

/** Only connections from inside the container (the deploy script via `docker exec`); never through a proxy. */
private val LOOPBACK = setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1")

/** Admin: what is playing right now and the transcoding state (administrators only). */
internal fun Route.adminPlaybackRoutes(
    catalog: CatalogContext,
    auth: AuthService,
) {
    systemActivityRoute(catalog)
    get("/api/v1/admin/playing") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val now = catalog.playing.current()
        val items =
            catalog.queue
                ?.summaries(now.map { it.itemId }.distinct())
                ?.associateBy { it.id }
                .orEmpty()
        call.respond(
            now.mapNotNull { p ->
                items[p.itemId]?.let {
                    NowPlayingResponse(
                        p.user,
                        p.profile,
                        p.device,
                        it.toResponse(),
                        if (it.kind == "episode") catalog.queries.detail(it.id)?.seriesTitle else null,
                        p.positionMs,
                        p.durationMs,
                        p.method,
                        p.hardware,
                        p.updatedAt.toString(),
                    )
                }
            },
        )
    }
    get("/api/v1/admin/playback-history") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val limit =
            call.request.queryParameters["limit"]
                ?.toIntOrNull()
                ?.coerceIn(1, MAX_HISTORY) ?: DEFAULT_HISTORY
        call.respond(
            catalog.playbackLog
                ?.recent(limit)
                .orEmpty()
                .map { it.toResponse() },
        )
    }
    get("/api/v1/admin/transcoding") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val t = catalog.transcodes
        call.respond(TranscodingResponse(t?.available == true, t?.hardwareDevice, t?.limit ?: 0, t?.active ?: 0))
    }
}

/** One watch in the playback history (Admin → Activity). */
@Serializable
data class PlaybackHistoryResponse(
    val id: Long,
    val user: String,
    val profile: String?,
    val itemId: Long?,
    val title: String,
    val device: String?,
    val ip: String?,
    val method: String,
    val hardware: Boolean,
    val sourceCodec: String?,
    val sourceWidth: Int?,
    val sourceHdr: String?,
    val startedAt: String,
    val lastSeenAt: String,
    val startPositionMs: Long,
    val positionMs: Long,
    val durationMs: Long?,
    val watchedMs: Long,
    val startupMs: Int?,
    val stalls: Int,
    val stallMs: Long,
    val droppedFrames: Int,
    val bandwidthKbps: Int?,
    val error: String?,
)

private const val DEFAULT_HISTORY = 100
private const val MAX_HISTORY = 500

private fun cz.klucon.lumaframe.server.storage.PlaybackRecord.toResponse() =
    PlaybackHistoryResponse(
        id,
        user,
        profile,
        itemId,
        title,
        device,
        ip,
        method,
        hardware,
        sourceCodec,
        sourceWidth,
        sourceHdr,
        startedAt.toString(),
        lastSeenAt.toString(),
        startPositionMs,
        positionMs,
        durationMs,
        watchedMs,
        stats.startupMs,
        stats.stalls,
        stats.stallMs,
        stats.droppedFrames,
        stats.bandwidthKbps,
        stats.error,
    )

private fun Route.systemActivityRoute(catalog: CatalogContext) {
    get("/api/v1/system/activity") {
        // Only directly from this machine: a request through a reverse proxy on localhost carries forwarding headers.
        val proxied = call.request.headers["X-Forwarded-For"] != null || call.request.headers["Forwarded"] != null
        if (call.request.local.remoteAddress !in LOOPBACK || proxied) {
            return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "Not found")
        }
        call.respond(
            SystemActivityResponse(
                catalog.playing.current().size,
                (
                    catalog.live
                        ?.streams
                        ?.active()
                        ?.size ?: 0
                ) + (catalog.live?.radio?.active() ?: 0),
            ),
        )
    }
}
