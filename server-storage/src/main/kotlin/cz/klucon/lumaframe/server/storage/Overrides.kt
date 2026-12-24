/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Reading manual edits for the detail: field text and genres (canonical keys). */
internal object Overrides {
    fun text(
        manual: Map<String, String>,
        field: String,
    ): String? = manual[field]?.let { runCatching { (Json.parseToJsonElement(it) as? JsonPrimitive)?.contentOrNull }.getOrNull() }

    /** Manual genres as key → key (the API adds the name from the canonical list); null = no manual edit. */
    fun genres(manual: Map<String, String>): Map<String, String>? =
        manual["genres"]?.let { json ->
            runCatching { (Json.parseToJsonElement(json) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } }
                .getOrNull()
                ?.associateWith { it }
        }
}
