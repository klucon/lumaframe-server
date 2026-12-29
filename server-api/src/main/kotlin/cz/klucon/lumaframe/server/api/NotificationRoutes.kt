/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.storage.NotificationKind
import cz.klucon.lumaframe.server.storage.NotificationReader
import cz.klucon.lumaframe.server.storage.NotificationStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable

/** A notification; the client composes the text by [kind] in its language. */
@Serializable
data class NotificationResponse(
    val id: Long,
    /**
     * new-episode, downloaded, download-failed, disk-low, folder-missing, task-failed, live-outage, recorded, recording-failed,
     * request-new, request-answered;
     * the client skips an unknown kind.
     */
    val kind: String,
    /** What it concerns: a series, add-on or provider name, a disk label, a task key. */
    val subject: String,
    val detail: String?,
    /** The number of episodes or downloaded files. */
    val amount: Int,
    /** An episode (one new) or a series (several new episodes). */
    val itemId: Long?,
    val at: String,
    val read: Boolean,
    /** Without a title: the library to open (sorted by date added), e.g. where an add-on downloaded files. */
    val libraryId: Long?,
    /** Without a title: the add-on whose page opens (a failed download), administrators only. */
    val extensionId: String?,
)

@Serializable
data class NotificationsResponse(
    val unread: Int,
    val items: List<NotificationResponse>,
)

/** Read up to the notification [upTo] inclusive; newer ones stay unread. */
@Serializable
data class NotificationsReadRequest(
    val upTo: Long,
)

/** Enabling one notification kind. */
@Serializable
data class NotificationSetting(
    val kind: String,
    val enabled: Boolean,
)

/** Notifications of the signed-in user and profile: list, reading, deletion and kind selection. */
internal fun Route.notificationRoutes(
    store: NotificationStore,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/notifications") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val libraries = profiles.visibleLibraries(session).map { it.id }
        val items =
            store.list(NotificationReader(session.user.id, session.profileId, seesServer(session), libraries)).map {
                NotificationResponse(
                    it.id,
                    it.kind.code,
                    it.subject,
                    it.detail,
                    it.amount,
                    it.itemId,
                    it.at.toString(),
                    it.read,
                    it.link.libraryId?.takeIf { id -> id in libraries },
                    it.link.extensionId,
                )
            }
        call.respond(NotificationsResponse(items.count { !it.read }, items))
    }
    post("/api/v1/notifications/read") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val body = call.receiveOrNull<NotificationsReadRequest>() ?: return@post
        store.markRead(session.user.id, session.profileId, body.upTo)
        call.respond(HttpStatusCode.NoContent)
    }
    delete("/api/v1/notifications") {
        val session = auth.requireSessionWithCsrf(call) ?: return@delete
        store.delete(session.user.id, session.profileId, null)
        call.respond(HttpStatusCode.NoContent)
    }
    delete("/api/v1/notifications/{id}") {
        val session = auth.requireSessionWithCsrf(call) ?: return@delete
        val id =
            call.parameters["id"]?.toLongOrNull()?.takeIf { it > 0 }
                ?: return@delete call.respondProblem(
                    HttpStatusCode.NotFound,
                    "not-found",
                    "The notification does not exist",
                    "notification",
                )
        store.delete(session.user.id, session.profileId, id)
        call.respond(HttpStatusCode.NoContent)
    }
    notificationSettingRoutes(store, auth)
}

/** Notification kinds apply to the whole account; only the main profile changes them. */
private fun Route.notificationSettingRoutes(
    store: NotificationStore,
    auth: AuthService,
) {
    get("/api/v1/notifications/settings") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val muted = store.muted(session.user.id)
        call.respond(NotificationKind.available(seesServer(session)).map { NotificationSetting(it.code, it !in muted) })
    }
    put("/api/v1/notifications/settings") {
        val session = auth.requireSessionWithCsrf(call) ?: return@put
        val body = call.receiveOrNull<NotificationSetting>() ?: return@put
        val kind = NotificationKind.of(body.kind)?.takeIf { it in NotificationKind.available(seesServer(session)) }
        when {
            session.profileId != null ->
                call.respondProblem(HttpStatusCode.Forbidden, "forbidden", "Only the main profile sets notifications")
            kind == null -> call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Unknown notification kind", "kind")
            else -> {
                store.setEnabled(session.user.id, kind, body.enabled)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

/** Only administrators in the main profile see operational notifications; profiles are always restricted. */
private fun seesServer(session: AuthenticatedSession) = session.user.role == Role.ADMIN && session.profileId == null
