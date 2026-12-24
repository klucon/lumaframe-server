/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.extensions.InvalidExtensionException
import cz.klucon.lumaframe.server.extensions.downloads.DownloadItems
import cz.klucon.lumaframe.server.storage.AddonItem
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** An item of a download add-on, for example a watched channel. */
@Serializable
data class AddonItemResponse(
    val id: Long,
    val enabled: Boolean,
    /** The item's setting values per the add-on manifest. */
    val values: Map<String, String>,
    /** Start of the last download; null = not run yet. */
    val lastRun: String?,
    val lastOk: Boolean?,
    val lastMessage: String?,
    /** The number of files downloaded by the last run. */
    val lastCount: Int?,
)

/** A new item or a change; an omitted field = unchanged, a null value deletes the setting. */
@Serializable
data class AddonItemRequest(
    val enabled: Boolean? = null,
    val values: Map<String, String?>? = null,
)

private fun AddonItem.toResponse() = AddonItemResponse(id, enabled, values, lastRun?.toString(), lastOk, lastMessage, lastCount)

internal fun Route.addonItemRoutes(
    items: DownloadItems,
    auth: AuthService,
) {
    get("/api/v1/admin/extensions/{id}/items") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val list = withContext(Dispatchers.IO) { items.list(call.parameters["id"].orEmpty()) }
        if (list == null) return@get call.notFound("extension")
        call.respond(list.map { it.toResponse() })
    }
    post("/api/v1/admin/extensions/{id}/items") {
        auth.requireAdmin(call) ?: return@post
        val body = call.receiveOrNull<AddonItemRequest>() ?: return@post
        val created =
            itemAction(call) { items.create(call.parameters["id"].orEmpty(), body.enabled ?: true, body.values.orEmpty()) }
                ?: return@post
        call.respond(HttpStatusCode.Created, created.toResponse())
    }
    singleItemRoutes(items, auth)
}

private fun Route.singleItemRoutes(
    items: DownloadItems,
    auth: AuthService,
) {
    patch("/api/v1/admin/extension-items/{item}") {
        auth.requireAdmin(call) ?: return@patch
        val id = call.parameters["item"]?.toLongOrNull() ?: return@patch call.notFound("item")
        val body = call.receiveOrNull<AddonItemRequest>() ?: return@patch
        val updated = itemAction(call) { items.update(id, body.enabled, body.values) } ?: return@patch
        call.respond(updated.toResponse())
    }
    delete("/api/v1/admin/extension-items/{item}") {
        auth.requireAdmin(call) ?: return@delete
        val id = call.parameters["item"]?.toLongOrNull()
        if (id == null || !withContext(Dispatchers.IO) { items.delete(id) }) return@delete call.notFound("item")
        call.respond(HttpStatusCode.NoContent)
    }
    post("/api/v1/admin/extension-items/{item}/run") {
        auth.requireAdmin(call) ?: return@post
        val id = call.parameters["item"]?.toLongOrNull()
        if (id == null || !withContext(Dispatchers.IO) { items.runNow(id) }) return@post call.notFound("item")
        call.respond(HttpStatusCode.Accepted)
    }
}

private suspend fun ApplicationCall.notFound(what: String) =
    respondProblem(
        HttpStatusCode.NotFound,
        "not-found",
        if (what ==
            "item"
        ) {
            "The item does not exist"
        } else {
            "The add-on does not exist"
        },
        what,
    )

/** An item action: a null result = 404, invalid values = 422 with the same reasons as add-on settings. */
private suspend fun itemAction(
    call: ApplicationCall,
    block: () -> AddonItem?,
): AddonItem? =
    try {
        withContext(Dispatchers.IO) { block() } ?: null.also { call.notFound("item") }
    } catch (e: InvalidExtensionException) {
        call.respondProblem(HttpStatusCode.UnprocessableEntity, "invalid-extension", e.message ?: e.reason, e.reason, e.params)
        null
    }
