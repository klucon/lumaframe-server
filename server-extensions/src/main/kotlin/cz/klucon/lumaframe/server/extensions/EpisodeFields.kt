/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** Episode data for a file that contains several episodes: titles and descriptions joined, duration summed. */
internal object EpisodeFields {
    fun merge(parts: List<Map<String, JsonElement>>): Map<String, JsonElement>? {
        if (parts.size <= 1) return parts.firstOrNull()

        fun texts(key: String) = parts.mapNotNull { (it[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
        val out = parts.first().toMutableMap()
        texts("title").takeIf { it.isNotEmpty() }?.let { out["title"] = JsonPrimitive(it.joinToString(" / ")) }
        texts("plot").takeIf { it.isNotEmpty() }?.let { out["plot"] = JsonPrimitive(it.joinToString("\n\n")) }
        parts.mapNotNull { (it["runtime"] as? JsonPrimitive)?.intOrNull }.takeIf { it.isNotEmpty() }?.let {
            out["runtime"] =
                JsonPrimitive(it.sum())
        }
        return out
    }
}
