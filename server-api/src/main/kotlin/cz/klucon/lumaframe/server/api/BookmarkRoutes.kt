/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.storage.SceneBookmark
import cz.klucon.lumaframe.server.storage.SceneBookmarkStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable

@Serializable
data class SceneBookmarkRequest(
    val positionMs: Long,
    val fileId: Long? = null,
    val note: String = "",
)

@Serializable
data class SceneBookmarkNoteRequest(
    val note: String,
)

/** [preview] = the picture of the place (a frame of the file at the position), null = the file is not known or not a video. */
@Serializable
data class SceneBookmarkResponse(
    val id: Long,
    val item: ItemSummaryResponse,
    val fileId: Long?,
    val positionMs: Long,
    val note: String,
    val preview: String?,
    val createdAt: String,
)

private const val MAX_NOTE = 200

/** Titles with a picture of the place; a book bookmark (reader) has none. */
private val VIDEO_KINDS = setOf("movie", "episode", "video", "musicvideo")

private fun SceneBookmark.toResponse() =
    SceneBookmarkResponse(
        id,
        item.toResponse(),
        fileId,
        positionMs,
        note,
        fileId?.takeIf { item.kind in VIDEO_KINDS }?.let { "/api/v1/files/$it/preview?at=$positionMs" },
        createdAt.toString(),
    )

/** Scene bookmarks: own places in films and episodes with a note, synchronised between devices. */
internal fun Route.bookmarkRoutes(
    catalog: CatalogContext,
    store: SceneBookmarkStore,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/bookmarks") {
        val session = auth.sessionOf(call) ?: return@get call.unauthorized()
        val visible = profiles.visibleLibraries(session).map { it.id }
        call.respond(store.list(session.user.id, session.profileId, visible).map { it.toResponse() })
    }
    get("/api/v1/items/{id}/bookmarks") {
        val session = auth.sessionOf(call) ?: return@get call.unauthorized()
        val visible = profiles.visibleLibraries(session).map { it.id }
        val id = call.parameters["id"]?.toLongOrNull() ?: return@get call.noBookmarkItem()
        call.respond(store.list(session.user.id, session.profileId, visible, id).map { it.toResponse() })
    }
    post("/api/v1/items/{id}/bookmarks") { call.addBookmark(catalog, store, profiles, auth) }
    put("/api/v1/bookmarks/{id}") { call.changeBookmark(store, auth) }
    delete("/api/v1/bookmarks/{id}") {
        val session = auth.requireSessionWithCsrf(call) ?: return@delete
        val id = call.parameters["id"]?.toLongOrNull()
        if (id == null || !store.delete(session.user.id, session.profileId, id)) return@delete call.noBookmark()
        call.respond(HttpStatusCode.NoContent)
    }
}

private suspend fun ApplicationCall.noBookmarkItem() =
    respondProblem(HttpStatusCode.NotFound, "not-found", "The item does not exist", "item")

private suspend fun ApplicationCall.noBookmark() =
    respondProblem(HttpStatusCode.NotFound, "not-found", "The bookmark does not exist", "bookmark")

private suspend fun ApplicationCall.invalidBookmark(
    detail: String = "Check the position, the file and the note (at most $MAX_NOTE characters)",
) = respondProblem(HttpStatusCode.BadRequest, "invalid-request", detail, "bookmark")

private suspend fun ApplicationCall.addBookmark(
    catalog: CatalogContext,
    store: SceneBookmarkStore,
    profiles: ProfileService,
    auth: AuthService,
) {
    val session = auth.requireSessionWithCsrf(this) ?: return
    val body = receiveOrNull<SceneBookmarkRequest>() ?: return
    val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
    val detail = parameters["id"]?.toLongOrNull()?.let(catalog.queries::detail)?.takeIf { it.summary.libraryId in visible }
    val fileOk = body.fileId == null || detail?.files?.any { it.id == body.fileId } == true
    val valid = body.positionMs >= 0 && body.note.length <= MAX_NOTE && fileOk
    val id =
        if (detail != null && valid) {
            store.add(session.user.id, session.profileId, detail.summary.id, fileId(body, detail), body.positionMs, body.note.trim())
        } else {
            null
        }
    when {
        detail == null -> noBookmarkItem()
        !valid -> invalidBookmark()
        id == null -> invalidBookmark("The title already has ${SceneBookmarkStore.MAX_PER_ITEM} bookmarks")
        else ->
            respond(
                HttpStatusCode.Created,
                store
                    .list(session.user.id, session.profileId, visible, detail.summary.id)
                    .first {
                        it.id ==
                            id
                    }.toResponse(),
            )
    }
}

private suspend fun ApplicationCall.changeBookmark(
    store: SceneBookmarkStore,
    auth: AuthService,
) {
    val session = auth.requireSessionWithCsrf(this) ?: return
    val body = receiveOrNull<SceneBookmarkNoteRequest>() ?: return
    val id = parameters["id"]?.toLongOrNull()
    when {
        body.note.length > MAX_NOTE -> invalidBookmark()
        id == null || !store.setNote(session.user.id, session.profileId, id, body.note.trim()) -> noBookmark()
        else -> respond(HttpStatusCode.NoContent)
    }
}

/** The file for the preview: the one sent, else the only file of the title (TV clients do not send it). */
private fun fileId(
    body: SceneBookmarkRequest,
    detail: cz.klucon.lumaframe.server.storage.ItemDetail,
) = body.fileId ?: detail.files.singleOrNull()?.id
