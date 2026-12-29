/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.storage.MetadataHistoryStore
import cz.klucon.lumaframe.server.storage.OverrideStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable

@Serializable
data class MetadataChangeResponse(
    val id: Long,
    val field: String,
    /** The previous value as JSON (null = no value). */
    val oldValue: String?,
    /** The new value as JSON (null = the value was removed). */
    val newValue: String?,
    /** user | lock | nfo | filename | tag | provider:<id> */
    val source: String,
    /** The account of a manual change (null = scan or add-on, or a deleted account). */
    val actor: String?,
    val changedAt: String,
    /** The previous value can be restored (an editable field). */
    val restorable: Boolean,
)

@Serializable
data class MetadataHistoryResponse(
    val itemId: Long,
    val changes: List<MetadataChangeResponse>,
)

/** The metadata history of a title: who changed what and when, with restoring the previous value. */
internal fun Route.metadataHistoryRoutes(
    history: MetadataHistoryStore,
    overrides: OverrideStore,
    auth: AuthService,
) {
    get("/api/v1/admin/items/{id}/metadata/history") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull() ?: return@get call.respond(HttpStatusCode.NotFound)
        val changes =
            history.list(id).map {
                MetadataChangeResponse(
                    it.id,
                    it.field,
                    it.oldValue,
                    it.newValue,
                    it.source,
                    it.actor,
                    it.changedAt.toString(),
                    restorable = it.oldValue == null || normalize(it.field, it.oldValue!!) != null,
                )
            }
        call.respond(MetadataHistoryResponse(id, changes))
    }
    post("/api/v1/admin/items/{id}/metadata/history/{change}/restore") {
        val admin = auth.requireAdmin(call) ?: return@post
        val id = call.parameters["id"]?.toLongOrNull()
        val change =
            call.parameters["change"]?.toLongOrNull()?.let { c -> id?.let { history.get(it, c) } }
                ?: return@post call.respondProblem(HttpStatusCode.NotFound, "not-found", "The change does not exist", "metadata-change")
        val old = change.oldValue
        // No previous value: the field returns to its source (the manual edit is removed).
        val restored =
            if (old == null) {
                overrides.remove(change.itemId, change.field, admin.user.id)
                true
            } else {
                normalize(change.field, old)?.let { overrides.set(change.itemId, mapOf(change.field to it), admin.user.id) } ?: false
            }
        if (restored) {
            call.respond(HttpStatusCode.NoContent)
        } else {
            call.respondProblem(
                HttpStatusCode.Conflict,
                "conflict",
                "The previous value of ${change.field} cannot be restored",
                "metadata-restore",
                mapOf("field" to change.field),
            )
        }
    }
}
