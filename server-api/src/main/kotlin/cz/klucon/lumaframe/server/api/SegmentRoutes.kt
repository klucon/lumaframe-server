/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.library.segments.FfmpegFingerprint
import cz.klucon.lumaframe.server.library.segments.SegmentScanner
import cz.klucon.lumaframe.server.playback.FramePreviews
import cz.klucon.lumaframe.server.storage.SegmentStore
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.nio.file.Path
import javax.sql.DataSource

/** Supplementary data for the player: intros and credits, timeline previews and their detection. */
class PlayerExtras(
    val segments: SegmentStore,
    val previews: FramePreviews,
    val scanner: SegmentScanner,
) {
    companion object {
        fun create(
            dataSource: DataSource,
            ffmpeg: String,
            cacheDir: Path,
        ) = SegmentStore(
            dataSource,
        ).let { PlayerExtras(it, FramePreviews(ffmpeg, cacheDir), SegmentScanner(it, FfmpegFingerprint(ffmpeg))) }
    }
}

/** A file segment: `intro` = the opening theme, `credits` = the end credits. */
@Serializable
data class SegmentResponse(
    val kind: String,
    val startMs: Long,
    val endMs: Long,
    /** Set by the administrator (otherwise detected automatically). */
    val manual: Boolean,
)

/** A manual mark; without times = remove the segment (automatic detection does not restore it). */
@Serializable
data class SegmentRequest(
    val startMs: Long? = null,
    val endMs: Long? = null,
)

/** Segments for "Skip intro" and timeline previews. */
internal fun Route.segmentRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/files/{id}/segments") {
        val (fileId, _) = call.segmentFile(catalog, profiles, auth) ?: return@get
        val segments =
            withContext(Dispatchers.IO) {
                catalog.extras
                    ?.segments
                    ?.segments(fileId)
                    .orEmpty()
            }
        call.respond(segments.map { SegmentResponse(it.kind, it.startMs, it.endMs, it.manual) })
    }
    get("/api/v1/files/{id}/preview") {
        val (fileId, path) = call.segmentFile(catalog, profiles, auth) ?: return@get
        val at = call.request.queryParameters["at"]?.toLongOrNull() ?: 0
        val frame = withContext(Dispatchers.IO) { catalog.extras?.previews?.frame(fileId, Path.of(path), at) }
        if (frame == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The preview is not available", "preview")
        call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
        call.respond(LocalFileContent(frame.toFile(), ContentType.Image.JPEG))
    }
    put("/api/v1/admin/files/{id}/segments/{kind}") {
        auth.requireAdmin(call) ?: return@put
        val body = call.receiveOrNull<SegmentRequest>() ?: return@put
        val fileId = call.parameters["id"]?.toLongOrNull()?.takeIf { catalog.queries.filePath(it) != null }
        val kind = call.parameters["kind"]?.takeIf { it in SEGMENT_KINDS }
        val store = catalog.extras?.segments
        when {
            fileId == null || kind == null || store == null ->
                call.respondProblem(HttpStatusCode.NotFound, "not-found", "The file does not exist", "file")
            !body.valid() ->
                call.respondProblem(
                    HttpStatusCode.BadRequest,
                    "invalid-request",
                    "The segment end must be after the start",
                    "segment",
                )
            else -> {
                withContext(Dispatchers.IO) { store.setManual(fileId, kind, body.startMs?.let { it..body.endMs!! }) }
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

private val SEGMENT_KINDS = setOf("intro", "credits")

private fun SegmentRequest.valid(): Boolean =
    (startMs == null && endMs == null) || (startMs != null && endMs != null && startMs in 0 until endMs)

/** A file in a library visible to the session: (ID, path); otherwise it answers with an error and returns null. */
private suspend fun ApplicationCall.segmentFile(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
): Pair<Long, String>? {
    val session = auth.sessionOf(this)
    if (session == null) {
        respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        return null
    }
    val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
    val id = parameters["id"]?.toLongOrNull()
    val path = id?.let { catalog.queries.filePath(it) }?.takeIf { it.first in visible }?.second
    if (path == null) respondProblem(HttpStatusCode.NotFound, "not-found", "The file does not exist", "file")
    return path?.let { id to it }
}
