/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.library.Chapters
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.nio.file.Path

@Serializable
data class ChapterResponse(
    val title: String?,
    val startMs: Long,
)

/** File chapters for the player; only files in libraries visible to the session. */
internal fun Route.chapterRoute(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    segmentRoutes(catalog, profiles, auth)
    embeddedSubtitleRoute(catalog, profiles, auth)
    lyricsRoute(catalog, profiles, auth)
    get("/api/v1/files/{id}/chapters") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
        val path =
            call.parameters["id"]
                ?.toLongOrNull()
                ?.let { catalog.queries.filePath(it) }
                ?.takeIf { it.first in visible }
                ?.second
        val ffprobe = catalog.ffprobe
        when {
            path == null -> call.respondProblem(HttpStatusCode.NotFound, "not-found", "The file does not exist", "file")
            ffprobe == null -> call.respond(emptyList<ChapterResponse>())
            else -> {
                val chapters = runCatching { Chapters.read(ffprobe, path) }.getOrDefault(emptyList())
                call.respond(chapters.map { ChapterResponse(it.title, it.startMs) })
            }
        }
    }
}

/** Subtitles embedded in the video as WebVTT; image-based ones (PGS, VobSub) → 404. */
internal fun Route.embeddedSubtitleRoute(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/files/{id}/subtitles/{index}") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
        val fileId = call.parameters["id"]?.toLongOrNull()
        val index = call.parameters["index"]?.removeSuffix(".vtt")?.toIntOrNull()
        val path = fileId?.let { catalog.queries.filePath(it) }?.takeIf { it.first in visible }?.second
        val codec =
            fileId
                ?.let { catalog.queries.fileInfo(it) }
                ?.second
                ?.let(::mediaInfo)
                ?.subtitles
                ?.getOrNull(index ?: -1)
                ?.codec
        val vtt =
            if (path != null && index != null) {
                withContext(Dispatchers.IO) { catalog.embeddedSubtitles?.vtt(fileId, Path.of(path), index, codec) }
            } else {
                null
            }
        if (vtt ==
            null
        ) {
            return@get call.respondProblem(
                HttpStatusCode.NotFound,
                "not-found",
                "The subtitles cannot be converted",
                "subtitles-convert",
            )
        }
        call.response.header(HttpHeaders.CacheControl, "private, max-age=3600")
        call.respond(LocalFileContent(vtt.toFile(), ContentType("text", "vtt").withCharset(Charsets.UTF_8)))
    }
}
