/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.storage.LiveGroup
import cz.klucon.lumaframe.server.storage.LiveGroupStore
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
data class LiveGroupResponse(
    val id: Long,
    val name: String,
    val stations: Int,
)

@Serializable
data class LiveGroupsResponse(
    /** The apps show only channels filed into custom categories. */
    val active: Boolean,
    val groups: List<LiveGroupResponse>,
)

@Serializable
data class LiveGroupRequest(
    val name: String,
)

@Serializable
data class LiveGroupsRequest(
    val active: Boolean? = null,
    val order: List<Long>? = null,
)

@Serializable
data class LiveGroupStationsRequest(
    val stationIds: List<Long>,
    val member: Boolean,
)

private fun LiveGroup.toResponse() = LiveGroupResponse(id, name, stations)

private suspend fun ApplicationCall.nameTaken() =
    respondProblem(HttpStatusCode.Conflict, "name-taken", "A category with this name already exists", "name")

private suspend fun ApplicationCall.nameMissing() = respondProblem(HttpStatusCode.BadRequest, "invalid", "Enter the category name", "name")

/** Custom live TV categories: administrators only, they apply to the whole server. */
internal fun Route.liveGroupRoutes(
    live: LiveTvContext,
    auth: AuthService,
) {
    val store = live.stations.groups
    get("/api/v1/admin/live/groups") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(LiveGroupsResponse(store.active, store.groups().map { it.toResponse() }))
    }
    post("/api/v1/admin/live/groups") {
        auth.requireAdmin(call) ?: return@post
        val body = call.receiveOrNull<LiveGroupRequest>() ?: return@post
        val name = body.name.trim().take(MAX_NAME)
        if (name.isEmpty()) return@post call.nameMissing()
        store.create(name)?.let { call.respond(it.toResponse()) } ?: call.nameTaken()
    }
    put("/api/v1/admin/live/groups") {
        auth.requireAdmin(call) ?: return@put
        val body = call.receiveOrNull<LiveGroupsRequest>() ?: return@put
        // Without filed channels live TV would be empty in the apps.
        if (body.active == true && store.membership().isEmpty()) {
            return@put call.respondProblem(HttpStatusCode.BadRequest, "empty", "First file at least one channel into categories", "active")
        }
        body.order?.let { store.order(it) }
        body.active?.let { store.active = it }
        call.respond(HttpStatusCode.NoContent)
    }
    liveGroupRoute(store, auth)
}

/** One custom category: name, deletion and channel filing. */
private fun Route.liveGroupRoute(
    store: LiveGroupStore,
    auth: AuthService,
) {
    put("/api/v1/admin/live/groups/{id}") {
        auth.requireAdmin(call) ?: return@put
        val body = call.receiveOrNull<LiveGroupRequest>() ?: return@put
        val name = body.name.trim().take(MAX_NAME)
        if (name.isEmpty()) return@put call.nameMissing()
        if (store.rename(call.groupId(), name)) call.respond(HttpStatusCode.NoContent) else call.nameTaken()
    }
    delete("/api/v1/admin/live/groups/{id}") {
        auth.requireAdmin(call) ?: return@delete
        if (store.delete(call.groupId())) {
            call.respond(HttpStatusCode.NoContent)
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The category does not exist", "group")
        }
    }
    put("/api/v1/admin/live/groups/{id}/stations") {
        auth.requireAdmin(call) ?: return@put
        val body = call.receiveOrNull<LiveGroupStationsRequest>() ?: return@put
        call.respond(LiveCountResponse(store.assign(call.groupId(), body.stationIds, body.member)))
    }
}

private fun ApplicationCall.groupId(): Long = parameters["id"]?.toLongOrNull() ?: 0
