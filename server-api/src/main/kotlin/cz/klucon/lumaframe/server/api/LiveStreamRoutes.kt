/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.playback.LiveCommands
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun Route.liveFileRoute(
    live: LiveTvContext,
    auth: AuthService? = null,
) {
    // Live stream tracks: audio and text subtitles from the input header; known only after FFmpeg starts.
    get("/api/v1/live/{session}/tracks") {
        val stream = live.streams.get(call.parameters["session"].orEmpty(), liveOwner(call))
        if (stream == null) {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The live stream does not exist or has ended", "live")
            return@get
        }
        val tracks = stream.tracks
        call.respond(
            LiveTracksResponse(
                ready = tracks != null,
                audio = tracks?.audio.orEmpty().map { it.toResponse() },
                subtitles = tracks?.subtitles.orEmpty().map { it.toResponse() },
                audioIndex = stream.audio,
                subtitleIndex = stream.subtitle,
                video = tracks?.video?.toResponse(),
            ),
        )
    }
    get("/api/v1/live/{session}/{name}") {
        // A signed-out session gets no more segments.
        val valid = auth == null || auth.sessionOf(call) != null
        val stream = live.streams.get(call.parameters["session"].orEmpty(), liveOwner(call))?.takeIf { valid }
        val name = call.parameters["name"].orEmpty()
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        when {
            stream == null ->
                call.respondProblem(
                    HttpStatusCode.NotFound,
                    "not-found",
                    "The live stream does not exist or has ended",
                    "live",
                )
            // The master playlist with codecs: the player immediately recognises video it cannot play and asks for transcoding.
            name == MASTER ->
                withContext(Dispatchers.IO) {
                    live.watch.heartbeat(liveOwner(call))
                    val playlist = live.streams.playlist(stream, liveOwner(call))
                    live.outages.started(stream, playlist != null)
                    playlist?.let {
                        stream.takeUnconfirmed()?.let { id -> live.checker.playing(id, stream.tracks?.video) }
                        live.codecs.master(stream, it)
                    }
                }.let { call.respondPlaylist(it) }
            name == "index.m3u8" -> {
                live.watch.heartbeat(liveOwner(call))
                call.respondPlaylist(withContext(Dispatchers.IO) { live.streams.playlist(stream, liveOwner(call)) })
            }
            name == LiveCommands.SUBTITLE_PLAYLIST ->
                call.respondPlaylist(withContext(Dispatchers.IO) { stream.subtitles(liveOwner(call)) })
            else ->
                live.streams.segment(stream, name)?.let { call.respond(LocalFileContent(it.toFile(), segmentType(name))) }
                    ?: call.respondProblem(HttpStatusCode.NotFound, "not-found", "The segment is no longer available", "segment")
        }
    }
}

/** The HLS playlist; null = the stream did not start. */
private suspend fun ApplicationCall.respondPlaylist(text: String?) =
    if (text != null) {
        respondText(text, ContentType("application", "vnd.apple.mpegurl"))
    } else {
        respondProblem(HttpStatusCode.BadGateway, "live-failed", "The channel is not broadcasting or the connection failed", "start")
    }
