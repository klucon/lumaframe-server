/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.library.Languages
import cz.klucon.lumaframe.server.playback.OfflineJob
import cz.klucon.lumaframe.server.playback.OfflineLimitException
import cz.klucon.lumaframe.server.playback.OfflineManager
import cz.klucon.lumaframe.server.playback.OfflineQuality
import cz.klucon.lumaframe.server.playback.OfflineSource
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import java.nio.file.Path

/** A request to download a file for the road. */
@Serializable
data class OfflineNewRequest(
    /** sd (854 px) | hd (1280 px) */
    val quality: String = "sd",
    /** Index among the file's audio tracks; null = the profile's language, else the first. */
    val audioTrack: Int? = null,
)

/** A download for the road and its state. */
@Serializable
data class OfflineJobResponse(
    val id: String,
    val fileId: Long,
    val quality: String,
    /** queued | running | ready | failed */
    val state: String,
    /** 0–100 */
    val progress: Int,
    val durationMs: Long,
    /** Size of the finished file; null while not ready. */
    val sizeBytes: Long?,
    /** Where to download the finished file; null while not ready. */
    val url: String?,
    /** Queued until the server's maintenance window opens. */
    val waitingForWindow: Boolean = false,
)

/**
 * Downloads for the road: the server converts a title into one smaller MP4 that the phone saves and plays
 * without a network. A download belongs to the account and profile; the title must stay visible in the profile.
 */
fun Route.offlineRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    val manager = catalog.offline ?: return
    post("/api/v1/files/{id}/offline") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val body = call.receiveOrNull<OfflineNewRequest>() ?: return@post
        call.addOffline(manager, catalog, profiles, session, body)
    }
    get("/api/v1/offline") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        call.respond(manager.list(offlineOwner(session)).map { it.toResponse() })
    }
    offlineJobRoutes(manager, catalog, profiles, auth)
}

private suspend fun ApplicationCall.addOffline(
    manager: OfflineManager,
    catalog: CatalogContext,
    profiles: ProfileService,
    session: AuthenticatedSession,
    body: OfflineNewRequest,
) {
    val fileId = parameters["id"]?.toLongOrNull()
    val path = fileId?.let { catalog.queries.filePath(it) }?.takeIf { it.first in visibleIds(profiles, session) }?.second
    val info = fileId?.let { catalog.queries.fileInfo(it) }?.second?.let(::mediaInfo)
    val quality = OfflineQuality.of(body.quality)
    val durationMs = info?.durationMs
    when {
        fileId == null || path == null -> respondProblem(HttpStatusCode.NotFound, "not-found", "The file does not exist", "file")
        quality == null -> respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Unknown quality", "quality")
        !manager.available ->
            respondProblem(
                HttpStatusCode.ServiceUnavailable,
                "transcode-unavailable",
                "Transcoding is not available (FFmpeg is missing)",
            )
        durationMs == null -> respondProblem(HttpStatusCode.Conflict, "not-analyzed", "The file has not been analysed yet")
        else -> {
            val audio =
                body.audioTrack?.takeIf { it in info.audio.indices }
                    ?: preferredAudio(info, profiles.preferences.get(session).audioLanguage)
            val source = OfflineSource(Path.of(path), durationMs, audio, toneMap = (info.video?.hdr ?: "SDR") != "SDR")
            try {
                respond(HttpStatusCode.Accepted, manager.add(offlineOwner(session), fileId, quality, source).toResponse())
            } catch (e: OfflineLimitException) {
                respondProblem(HttpStatusCode.Conflict, "offline-limit", e.message ?: "limit")
            }
        }
    }
}

/** The track in the profile's language; null = the first track. */
private fun preferredAudio(
    info: MediaInfoResponse,
    language: String?,
): Int? =
    language?.let { lang ->
        info.audio.indexOfFirst { it.language != null && Languages.normalize(it.language) == Languages.normalize(lang) }.takeIf { it >= 0 }
    }

private fun Route.offlineJobRoutes(
    manager: OfflineManager,
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/offline/{id}") {
        val job = call.job(manager, auth) ?: return@get
        call.respond(job.toResponse())
    }
    get("/api/v1/offline/{id}/file") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val job = manager.get(call.parameters["id"].orEmpty(), offlineOwner(session))
        // the title must still be visible in the profile (for example after a library was hidden from the kids profile)
        val visible = job?.let { catalog.queries.filePath(it.fileId) }?.first in visibleIds(profiles, session)
        when {
            job == null || !visible -> call.respondProblem(HttpStatusCode.NotFound, "not-found", "The download does not exist", "offline")
            job.sizeBytes == null -> call.respondProblem(HttpStatusCode.Conflict, "not-ready", "The download is not ready yet")
            else -> {
                call.response.header(HttpHeaders.ContentDisposition, attachment("lumaframe-${job.fileId}-${job.quality.key}.mp4"))
                call.respond(LocalFileContent(job.output.toFile(), ContentType.Video.MP4))
            }
        }
    }
    delete("/api/v1/offline/{id}") {
        val session = auth.requireSessionWithCsrf(call) ?: return@delete
        if (manager.delete(call.parameters["id"].orEmpty(), offlineOwner(session))) {
            call.respond(HttpStatusCode.NoContent)
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The download does not exist", "offline")
        }
    }
}

private suspend fun ApplicationCall.job(
    manager: OfflineManager,
    auth: AuthService,
): OfflineJob? {
    val session =
        auth.sessionOf(this) ?: return null.also { respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in") }
    return manager.get(parameters["id"].orEmpty(), offlineOwner(session))
        ?: null.also { respondProblem(HttpStatusCode.NotFound, "not-found", "The download does not exist", "offline") }
}

/** A download belongs to the account and profile (not to one sign-in – the phone may sign in again). */
private fun offlineOwner(session: AuthenticatedSession): String = "${session.user.id}#${session.profileId ?: 0}"

private fun visibleIds(
    profiles: ProfileService,
    session: AuthenticatedSession,
): Set<Long> = profiles.visibleLibraries(session).map { it.id }.toSet()

private fun OfflineJob.toResponse() =
    OfflineJobResponse(
        id,
        fileId,
        quality.key,
        state.key,
        progress,
        durationMs,
        sizeBytes,
        sizeBytes?.let { "/api/v1/offline/$id/file" },
        waitingForWindow,
    )
