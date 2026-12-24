/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.tmdb

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** Reading values from TMDB responses. */
internal object TmdbJson {
    fun names(list: List<JsonObject>) = list.mapNotNull { text(it, "name") }

    fun list(
        o: JsonObject,
        key: String,
    ): JsonArray? =
        names(
            o[key]?.jsonArray.orEmpty().map {
                it.jsonObject
            },
        ).takeIf { it.isNotEmpty() }?.let { JsonArray(it.map(::JsonPrimitive)) }

    /** The movie's age rating for the metadata country, otherwise the USA. */
    fun movieCertification(
        o: JsonObject,
        country: String,
    ): String? {
        val results =
            o["release_dates"]
                ?.jsonObject
                ?.get("results")
                ?.jsonArray
                .orEmpty()
                .map { it.jsonObject }

        fun of(code: String) =
            results
                .firstOrNull { text(it, "iso_3166_1") == code }
                ?.get("release_dates")
                ?.jsonArray
                .orEmpty()
                .firstNotNullOfOrNull { text(it.jsonObject, "certification") }
        return of(country) ?: of("US")
    }

    fun tvCertification(
        o: JsonObject,
        country: String,
    ): String? {
        val results =
            o["content_ratings"]
                ?.jsonObject
                ?.get("results")
                ?.jsonArray
                .orEmpty()
                .map { it.jsonObject }
        return (results.firstOrNull { text(it, "iso_3166_1") == country } ?: results.firstOrNull { text(it, "iso_3166_1") == "US" })
            ?.let { text(it, "rating") }
    }

    fun text(
        o: JsonObject,
        key: String,
    ): String? = (o[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    fun str(value: String?): JsonPrimitive? = value?.let(::JsonPrimitive)
}
