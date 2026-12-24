/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.external.ExternalExtension
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A video-on-demand add-on action; the catalog (`browse`) from memory. The catalog and search get the selected categories
 * only when the administrator selected some for the add-on (none = all; other add-ons do not know the field).
 */
internal fun invokeVod(
    registry: ExtensionRegistry,
    id: String,
    action: String,
    body: JsonObject,
): kotlinx.serialization.json.JsonElement? {
    val categories = registry.vodCategories(id).takeIf { action in CATEGORY_ACTIONS && it.isNotEmpty() }
    val request = categories?.let { JsonObject(body + ("categories" to JsonArray(it.map(::JsonPrimitive)))) } ?: body
    return if (action == "browse") {
        BROWSE_CACHE.get(id) { registry.invokeExternal(id, action, request) }
    } else {
        registry.invokeExternal(id, action, request)
    }
}

private val CATEGORY_ACTIONS = setOf("browse", "search")

/** After a category change the catalog is reloaded. */
internal fun forgetVodCatalog(id: String) = BROWSE_CACHE.forget(id)

/**
 * The action response for the client: a file through the server (Xtream Codes), otherwise a check by action;
 * the detail with poster, title and duration from TMDB.
 */
internal fun vodResult(
    registry: ExtensionRegistry,
    addon: ExternalExtension,
    action: String,
    result: JsonElement?,
    vastAds: Boolean,
): JsonElement? {
    val file = action == "playback" && (result as? JsonObject)?.vodText("protocol") == "file"
    // A file through the server: the address with credentials stays on the server.
    if (file) return fileStreamPlayback(FILE_STREAMS, result, registry.externalEndpoints(addon.manifest.id))
    val checked = vodResponse(action, result, addon.manifest.domains, vastAds)
    return if (action == "detail" &&
        checked is JsonObject
    ) {
        VOD_FACTS.fill(registry, VOD_POSTERS.fill(registry, checked, wait = true))
    } else {
        checked
    }
}
