/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.extensions.subtitles.SubtitleException
import cz.klucon.lumaframe.server.extensions.subtitles.SubtitleService
import cz.klucon.lumaframe.server.storage.SubtitleDownload
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class SubtitleHitResponse(
    /** The add-on offering the subtitles. */
    val provider: String,
    /** The identifier for download. */
    val id: String,
    val language: String,
    val name: String,
    val downloads: Int,
    /** Timed exactly for this file (hash match). */
    val hashMatch: Boolean,
    val forced: Boolean,
    val sdh: Boolean,
)

@Serializable
data class SubtitleDownloadResponse(
    val id: Long,
    /** The subtitle file name (without the path). */
    val name: String,
    val language: String,
    val provider: String,
    val createdAt: String,
)

@Serializable
data class SubtitleSearchResponse(
    val hits: List<SubtitleHitResponse>,
    /** Add-on errors (id → message), for example an invalid key or a used-up limit. */
    val errors: Map<String, String>,
    /** Subtitles the server downloaded for the file (they can be removed). */
    val downloaded: List<SubtitleDownloadResponse>,
)

@Serializable
data class SubtitleDownloadRequest(
    val provider: String,
    val id: String,
    val language: String,
    val forced: Boolean = false,
    val sdh: Boolean = false,
)

private fun SubtitleDownload.toResponse() =
    SubtitleDownloadResponse(id, path.substringAfterLast('/'), language, provider, createdAt.toString())

/** Subtitles from add-ons in the admin: search for a video file, download next to the video and removal of a downloaded one. */
internal fun Route.subtitleRoutes(
    service: SubtitleService,
    auth: AuthService,
) {
    get("/api/v1/admin/files/{id}/subtitles") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()
        val languages =
            call.request.queryParameters["languages"]
                .orEmpty()
                .split(
                    ',',
                ).map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
        val found = id?.let { withContext(Dispatchers.IO) { service.search(it, languages) } }
        if (id == null ||
            found == null
        ) {
            return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The file does not exist", "file")
        }
        call.respond(
            SubtitleSearchResponse(
                found.hits.map { (p, h) -> SubtitleHitResponse(p, h.id, h.language, h.name, h.downloads, h.hashMatch, h.forced, h.sdh) },
                found.errors,
                service.downloads(id).map { it.toResponse() },
            ),
        )
    }
    post("/api/v1/admin/files/{id}/subtitles") {
        auth.requireAdmin(call) ?: return@post
        val id = call.parameters["id"]?.toLongOrNull() ?: return@post call.respond(HttpStatusCode.NotFound)
        val body = call.receiveOrNull<SubtitleDownloadRequest>() ?: return@post
        val done =
            subtitleAction(call) {
                service.download(id, body.provider, body.id, body.language.lowercase(), body.forced, body.sdh)
            } ?: return@post
        call.respond(HttpStatusCode.Created, done.toResponse())
    }
    delete("/api/v1/admin/subtitle-downloads/{id}") {
        auth.requireAdmin(call) ?: return@delete
        val id = call.parameters["id"]?.toLongOrNull() ?: return@delete call.respond(HttpStatusCode.NotFound)
        val removed = subtitleAction(call) { service.remove(id) ?: false } ?: return@delete
        if (removed) {
            call.respond(
                HttpStatusCode.NoContent,
            )
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The record does not exist", "subtitle")
        }
    }
}

/** Runs the action and translates a subtitle error to a response (null = already answered). */
private suspend fun <T> subtitleAction(
    call: ApplicationCall,
    block: () -> T,
): T? =
    try {
        withContext(Dispatchers.IO) { block() }
    } catch (e: SubtitleException) {
        val status =
            when (e.reason) {
                "not-found" -> HttpStatusCode.NotFound
                "exists", "changed" -> HttpStatusCode.Conflict
                "provider-error" -> HttpStatusCode.BadGateway
                else -> HttpStatusCode.UnprocessableEntity
            }
        call.respondProblem(status, e.reason, e.message ?: e.reason, e.reason)
        null
    }
