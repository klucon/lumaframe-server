/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.library.Languages
import cz.klucon.lumaframe.server.library.PlaybackDecider
import cz.klucon.lumaframe.server.library.PlaybackMode
import cz.klucon.lumaframe.server.playback.TranscodeBusyException
import cz.klucon.lumaframe.server.playback.TranscodeManager
import cz.klucon.lumaframe.server.playback.TranscodeOptions
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.nio.file.Path

/**
 * HLS transcoding: a session belongs to the sign-in that created it (token hash); segments are transcoded on demand.
 */
fun Route.hlsRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    val manager = catalog.transcodes ?: return
    post("/api/v1/files/{id}/hls") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val body =
            call.receiveOrNull<PlaybackRequest>()?.withProfileLanguage { profiles.preferences.get(session) }?.let {
                call.deviceAdjusted(catalog.devices, it)
            } ?: return@post
        val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
        val fileId = call.parameters["id"]?.toLongOrNull()
        val path = fileId?.let { catalog.queries.filePath(it) }?.takeIf { it.first in visible }?.second
        val info = fileId?.let { catalog.queries.fileInfo(it) }?.second?.let(::mediaInfo)
        when {
            path == null -> call.respondProblem(HttpStatusCode.NotFound, "not-found", "The file does not exist", "file")
            !manager.available ->
                call.respondProblem(
                    HttpStatusCode.ServiceUnavailable,
                    "transcode-unavailable",
                    "Transcoding is not available (FFmpeg is missing)",
                )
            info?.durationMs == null -> call.respondProblem(HttpStatusCode.Conflict, "not-analyzed", "The file has not been analysed yet")
            else -> {
                val name = session.user.displayName.ifBlank { session.user.username }
                call.start(manager, hlsOwner(call, session), Path.of(path), info, body)?.let { (mode, hw) ->
                    catalog.playing.stream(owner(call), name, session.profileName, session.device, mode, hw)
                }
            }
        }
    }
    hlsFileRoutes(manager, auth)
}

private fun Route.hlsFileRoutes(
    manager: TranscodeManager,
    auth: AuthService,
) {
    get("/api/v1/hls/{session}/{name}") {
        // Transcoding belongs to the session and profile: after sign-out or a profile switch (e.g. to kids) segments are no longer served.
        val hls = auth.sessionOf(call)?.let { manager.get(call.parameters["session"].orEmpty(), hlsOwner(call, it)) }
        val name = call.parameters["name"].orEmpty()
        val segment =
            SEGMENT
                .find(name)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        when {
            hls == null ->
                call.respondProblem(
                    HttpStatusCode.NotFound,
                    "not-found",
                    "The transcoding does not exist or has ended",
                    "transcode",
                )
            name == PLAYLIST ->
                manager.playlist(hls)?.let { call.respondText(it, ContentType("application", "vnd.apple.mpegurl")) }
                    ?: call.respondProblem(
                        HttpStatusCode.ServiceUnavailable,
                        "transcode-failed",
                        "Transcoding could not be started",
                        "start",
                    )
            segment != null ->
                manager.segment(hls, segment)?.let { call.respond(LocalFileContent(it.toFile(), ContentType("video", "mp2t"))) }
                    ?: call.respondProblem(
                        HttpStatusCode.ServiceUnavailable,
                        "transcode-failed",
                        "The segment could not be transcoded",
                        "segment",
                    )
            else -> call.respondProblem(HttpStatusCode.NotFound, "not-found", "Unknown transcoding file", "transcode-file")
        }
    }
    delete("/api/v1/hls/{session}") {
        val session = auth.requireSessionWithCsrf(call) ?: return@delete
        manager.close(call.parameters["session"].orEmpty(), hlsOwner(call, session))
        call.respond(HttpStatusCode.NoContent)
    }
}

private suspend fun ApplicationCall.start(
    manager: TranscodeManager,
    owner: String,
    path: Path,
    info: MediaInfoResponse,
    body: PlaybackRequest,
): Pair<String, Boolean>? {
    val capabilities = body.toCapabilities()
    val decision =
        PlaybackDecider.decide(
            cz.klucon.lumaframe.server.library.FileTech(
                info.container,
                info.video?.codec,
                info.video?.width,
                info.video?.hdr ?: "SDR",
                info.audio.map { it.codec to it.language },
            ),
            capabilities,
        )
    // Audio is transcoded to AAC, so the language is enough: the preferred one, else the track chosen by the decision, else the first.
    val audio =
        body.audioTrack?.takeIf { it in info.audio.indices } ?: body.languages.firstNotNullOfOrNull { lang ->
            info.audio.indexOfFirst { it.language != null && Languages.normalize(it.language) == Languages.normalize(lang) }.takeIf {
                it >=
                    0
            }
        } ?: decision.audioTrack ?: 0
    val options =
        TranscodeOptions(
            input = path,
            durationMs = info.durationMs ?: 0,
            audioTrack = audio,
            // Video is transcoded only when the client cannot play it (codec, resolution, HDR) or asked for transcoding after
            // remuxing failed; another container or unsupported audio only needs remuxing (audio is always transcoded to AAC).
            copyVideo = !body.transcode && decision.mode != PlaybackMode.UNKNOWN && decision.reasons.none { it in VIDEO_REASONS },
            maxWidth = body.maxWidth ?: TranscodeOptions.DEFAULT_MAX_WIDTH,
            toneMap = "hdr" in decision.reasons,
            videoCodec = info.video?.codec,
        )
    try {
        val s = manager.open(owner, options, body.startMs)
        val mode = if (options.copyVideo) "remux" else "transcode"
        respond(HlsSessionResponse(s.id, "/api/v1/hls/${s.id}/$PLAYLIST", mode, s.startMs))
        return mode to (!options.copyVideo && manager.hardwareDevice != null)
    } catch (e: TranscodeBusyException) {
        respondProblem(HttpStatusCode.ServiceUnavailable, "transcode-busy", e.message ?: "busy")
    }
    return null
}

/** The transcoding session owner = the sign-in token hash (no other device or user sees it). */
private fun owner(call: ApplicationCall): String = call.sessionToken()?.let { AuthService.tokenHash(it) } ?: ""

/** The transcoding owner: the session hash and the active profile. */
private fun hlsOwner(
    call: ApplicationCall,
    session: cz.klucon.lumaframe.server.auth.AuthenticatedSession,
): String = owner(call) + "#" + (session.profileId ?: 0)

private const val PLAYLIST = "index.m3u8"

/** Decision reasons that require transcoding the video (not only audio or the container). */
private val VIDEO_REASONS = setOf("video-codec", "resolution", "hdr")
private val SEGMENT = Regex("^seg(\\d+)\\.ts$")
