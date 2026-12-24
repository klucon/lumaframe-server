/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.external.AddonProviderFailure
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** The add-on's video-on-demand categories (movies / series) and whether the administrator selected them. */
@Serializable
data class VodCategoryResponse(
    val id: String,
    val name: String,
    /** movie | show */
    val kind: String?,
    val enabled: Boolean,
)

@Serializable
data class VodCategoriesRequest(
    val enabled: List<String>,
)

private val CATEGORY_ID = Regex("^[A-Za-z0-9:._-]{1,64}$")
private const val MAX_CATEGORIES = 5_000
private const val MAX_CATEGORY_NAME = 200

/**
 * Video-on-demand category selection: IPTV providers have thousands of titles in all languages; only categories the
 * administrator enables go to the catalog and search (none enabled = all).
 */
internal fun Route.vodCategoryRoutes(
    registry: ExtensionRegistry,
    auth: AuthService,
) {
    get("/api/v1/admin/vod/{id}/categories") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val id = call.parameters["id"].orEmpty()
        if (registry.external(id) == null) {
            return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The add-on has no video on demand", "addon")
        }
        val result =
            try {
                withContext(Dispatchers.IO) { registry.invokeExternal(id, "vod-categories", JsonObject(emptyMap())) }
            } catch (failure: AddonProviderFailure) {
                return@get call.respondProblem(
                    HttpStatusCode.BadGateway,
                    "addon-response",
                    "The add-on offers no category selection or did not respond",
                    failure.code,
                )
            }
        val enabled = registry.vodCategories(id).toSet()
        call.respond(
            (result as? JsonArray)
                .orEmpty()
                .filterIsInstance<JsonObject>()
                .take(MAX_CATEGORIES)
                .mapNotNull { c ->
                    val cid = c.vodText("id")?.takeIf { CATEGORY_ID.matches(it) }
                    val name =
                        c
                            .vodText("name")
                            ?.trim()
                            ?.take(MAX_CATEGORY_NAME)
                            ?.ifEmpty { null }
                    if (cid == null || name == null) null else VodCategoryResponse(cid, name, c.vodText("kind"), cid in enabled)
                },
        )
    }
    put("/api/v1/admin/vod/{id}/categories") {
        auth.requireAdmin(call) ?: return@put
        val id = call.parameters["id"].orEmpty()
        val body = call.receiveOrNull<VodCategoriesRequest>() ?: return@put
        if (registry.external(id) == null || body.enabled.size > MAX_CATEGORIES || !body.enabled.all { CATEGORY_ID.matches(it) }) {
            return@put call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Invalid category selection")
        }
        withContext(Dispatchers.IO) { registry.setVodCategories(id, body.enabled) }
        forgetVodCatalog(id)
        call.respond(HttpStatusCode.NoContent)
    }
}
