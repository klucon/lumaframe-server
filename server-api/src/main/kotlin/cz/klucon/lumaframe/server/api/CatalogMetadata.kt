/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.StoredField
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

private val lenient = Json { ignoreUnknownKeys = true }

/** Typed metadata from fields stored as JSON (an invalid value is skipped, the whole detail does not fail). */
internal fun metadata(
    fields: Map<String, StoredField>,
    genres: List<GenreResponse>,
    plot: String? = null,
): ItemMetadataResponse {
    fun el(name: String) = fields[name]?.let { runCatching { lenient.parseToJsonElement(it.json) }.getOrNull() }

    fun text(name: String) = (el(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

    fun list(name: String) = (el(name) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()

    fun number(name: String) = (el(name) as? JsonPrimitive)?.doubleOrNull
    // The description source only when the shown description really is the add-on's (NFO or a manual edit win).
    val sourced = plot != null && text("plot") == plot && fields["plotSource"]?.source == fields["plot"]?.source
    return ItemMetadataResponse(
        genres = genres,
        tags = list("tags"),
        studios = list("studios"),
        countries = list("countries"),
        tagline = text("tagline"),
        runtimeMinutes = number("runtime")?.toInt(),
        certification = text("certification"),
        premiered = text("premiered"),
        collection = text("collection"),
        rating = number("rating"),
        ratings =
            (el("ratings") as? JsonObject)
                ?.mapNotNull { (k, v) ->
                    (v as? JsonPrimitive)?.doubleOrNull?.let { k to it }
                }?.toMap()
                .orEmpty(),
        sources = fields.mapValues { it.value.source },
        locked = fields.filterValues { it.locked }.keys.sorted(),
        collectionIndex = number("collectionIndex"),
        language = text("language"),
        taken = text("taken"),
        camera = text("camera"),
        dimensions = text("dimensions"),
        plotSource = if (sourced) text("plotSource") else null,
        plotUrl = if (sourced) text("plotUrl") else null,
    )
}

private val mediaJson = Json { ignoreUnknownKeys = true }

/** Technical data stored as JSON; a damaged record is skipped (the detail does not fail because of it). */
internal fun mediaInfo(json: String): MediaInfoResponse? = runCatching { mediaJson.decodeFromString<MediaInfoResponse>(json) }.getOrNull()
