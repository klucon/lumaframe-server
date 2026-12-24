/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Episode order from the newest. */
internal const val NEWEST = "newest"

/** At most this many episode pages the server loads when it sorts itself (a season with hundreds of episodes). */
private const val MAX_EPISODE_PAGES = 60

/**
 * Season episodes from the newest: a page the add-on already sorted (`order: newest`) passes unchanged; otherwise the
 * server loads all pages of the season (from [first], further ones through [page]) and reverses them. The result is the whole
 * season without further pages.
 */
internal fun newestEpisodes(
    first: JsonElement?,
    page: (Int) -> JsonElement?,
): JsonElement? {
    if (first is JsonObject && first.vodText("order") == NEWEST) return first
    val items = mutableListOf<JsonElement>()
    var current = first
    var pages = 0
    var more = true
    while (more && pages < MAX_EPISODE_PAGES) {
        val list = ((current as? JsonObject)?.get("items") ?: current) as? JsonArray
        items += list.orEmpty()
        pages++
        val next = (current as? JsonObject)?.vodText("nextPosition")?.toIntOrNull()?.takeIf { it in vodEpisodePositions }
        more = next != null && !list.isNullOrEmpty()
        if (more) current = page(requireNotNull(next))
    }
    return if (first == null) null else JsonObject(mapOf("items" to JsonArray(items.reversed()), "order" to JsonPrimitive(NEWEST)))
}
