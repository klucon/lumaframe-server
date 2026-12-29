/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.storage.MediaRequest
import cz.klucon.lumaframe.server.storage.MediaRequestStore
import cz.klucon.lumaframe.server.storage.NewMediaRequest
import cz.klucon.lumaframe.server.storage.NotificationKind
import cz.klucon.lumaframe.server.storage.NotificationStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** A request for a film or series. */
@Serializable
data class MediaRequestResponse(
    val id: Long,
    /** movie | series */
    val kind: String,
    val title: String,
    val year: Int?,
    val tmdbId: String?,
    val note: String?,
    /** open | approved | rejected | done */
    val status: String,
    /** The administrator's answer. */
    val answer: String?,
    /** The title in the library once the request is done. */
    val itemId: Long?,
    /** Who asked (display name). */
    val user: String,
    val createdAt: String,
    val updatedAt: String,
)

@Serializable
data class MediaRequestNewRequest(
    val kind: String,
    val title: String,
    val year: Int? = null,
    val tmdbId: String? = null,
    val note: String? = null,
)

@Serializable
data class MediaRequestAnswerRequest(
    val status: String,
    val answer: String? = null,
)

internal fun Route.mediaRequestRoutes(
    store: MediaRequestStore,
    notifications: NotificationStore?,
    auth: AuthService,
) {
    get("/api/v1/requests") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        // All requests only for the administrator and only on request (Administration → Requests).
        val all = call.request.queryParameters["all"] == "1" && session.user.role == Role.ADMIN
        call.respond(withContext(Dispatchers.IO) { store.list(if (all) null else session.user.id).map { it.toResponse() } })
    }
    post("/api/v1/requests") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val body = runCatching { call.receive<MediaRequestNewRequest>() }.getOrNull()
        val request =
            body?.let(::validRequest)
                ?: return@post call.respondProblem(
                    HttpStatusCode.BadRequest,
                    "invalid-request",
                    "The title or kind is not valid",
                    "request",
                )
        val id =
            withContext(Dispatchers.IO) { store.add(session.user.id, session.profileId, request) }
                ?: return@post call.respondProblem(HttpStatusCode.BadRequest, "too-many-requests", "Too many open requests", "request")
        withContext(Dispatchers.IO) {
            notifications?.notifyAdmins(NotificationKind.REQUEST_NEW, request.title, session.user.displayName)
        }
        val created = withContext(Dispatchers.IO) { store.get(id) } ?: return@post call.respond(HttpStatusCode.Created)
        call.respond(HttpStatusCode.Created, created.toResponse())
    }
    delete("/api/v1/requests/{id}") {
        val session = auth.requireSessionWithCsrf(call) ?: return@delete
        val id = call.parameters["id"]?.toLongOrNull()
        val removed = id != null && withContext(Dispatchers.IO) { store.withdraw(session.user.id, id) }
        if (!removed) return@delete call.respondProblem(HttpStatusCode.NotFound, "not-found", "No open request of yours", "request")
        call.respond(HttpStatusCode.NoContent)
    }
    put("/api/v1/admin/requests/{id}") {
        auth.requireAdmin(call) ?: return@put
        call.answerRequest(store, notifications)
    }
}

private suspend fun io.ktor.server.application.ApplicationCall.answerRequest(
    store: MediaRequestStore,
    notifications: NotificationStore?,
) {
    val id = parameters["id"]?.toLongOrNull()
    val body = runCatching { receive<MediaRequestAnswerRequest>() }.getOrNull()
    if (body == null || body.status !in REQUEST_STATUSES) {
        return respondProblem(HttpStatusCode.BadRequest, "invalid-status", "The status is not valid", "status")
    }
    val answer =
        body.answer
            ?.trim()
            ?.take(REQUEST_TEXT_MAX)
            ?.takeIf { it.isNotEmpty() }
    val updated =
        withContext(Dispatchers.IO) {
            id?.let(store::get)?.let { request ->
                store.answer(request.id, body.status, answer)
                if (body.status != request.status) {
                    notifications?.notifyUser(request.userId, NotificationKind.REQUEST_ANSWERED, request.title, body.status)
                }
                store.get(request.id)
            }
        }
    if (updated == null) {
        respondProblem(HttpStatusCode.NotFound, "not-found", "The request does not exist", "request")
    } else {
        respond(updated.toResponse())
    }
}

/** A trimmed request, or null when the title is empty or the kind unknown. REQUEST_TMDB ID only digits. */
internal fun validRequest(body: MediaRequestNewRequest): NewMediaRequest? {
    val title = body.title.trim().take(REQUEST_TEXT_MAX)
    if (title.isEmpty() || body.kind !in REQUEST_KINDS) return null
    return NewMediaRequest(
        kind = body.kind,
        title = title,
        year = body.year?.takeIf { it in REQUEST_YEARS },
        tmdbId = body.tmdbId?.trim()?.takeIf { it.matches(REQUEST_TMDB) },
        note =
            body.note
                ?.trim()
                ?.take(REQUEST_NOTE_MAX)
                ?.takeIf { it.isNotEmpty() },
    )
}

internal fun MediaRequest.toResponse() =
    MediaRequestResponse(
        id,
        kind,
        title,
        year,
        tmdbId,
        note,
        status,
        answer,
        itemId,
        userName,
        createdAt.toString(),
        updatedAt.toString(),
    )

private val REQUEST_KINDS = setOf("movie", "series")
private val REQUEST_STATUSES = setOf("open", "approved", "rejected", "done")
private val REQUEST_TMDB = Regex("[0-9]{1,12}")
private val REQUEST_YEARS = 1870..2100
private const val REQUEST_TEXT_MAX = 200
private const val REQUEST_NOTE_MAX = 1000
