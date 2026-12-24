/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.tmdb

import cz.klucon.lumaframe.server.extensions.ExtensionContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder

/** TMDB API calls and title lookup (TMDB ID from the NFO, IMDb ID, otherwise name and year). */
internal class TmdbClient(
    val context: ExtensionContext,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun obj(path: String): JsonObject = json.parseToJsonElement(get(path)).jsonObject

    /** TMDB ID of a title of type [type] (movie | tv), or null when TMDB does not know it. */
    fun resolve(
        type: String,
        title: String,
        year: Int?,
        ids: Map<String, String>,
    ): String? =
        ids["tmdb"]?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?: ids["imdb"]?.takeIf { it.startsWith("tt") }?.let { byImdb(type, it) }
            ?: search(type, title, year)

    private fun byImdb(
        type: String,
        imdb: String,
    ): String? =
        obj("/3/find/${encode(imdb)}?external_source=imdb_id")["${type}_results"]
            ?.jsonArray
            ?.firstOrNull()
            ?.jsonObject
            ?.get("id")
            ?.jsonPrimitive
            ?.intOrNull
            ?.toString()

    /** Search by name: with a known year only a result with year ±1 (otherwise nothing – better nothing than a wrong movie). */
    private fun search(
        type: String,
        title: String,
        year: Int?,
    ): String? {
        val yearParam = year?.let { if (type == "movie") "&year=$it" else "&first_air_date_year=$it" }.orEmpty()
        val results =
            obj("/3/search/$type?query=${encode(title)}$yearParam")["results"]?.jsonArray.orEmpty().map { it.jsonObject }.ifEmpty {
                // The year from the file name may be the disc release year – try once more without it.
                if (year ==
                    null
                ) {
                    emptyList()
                } else {
                    obj("/3/search/$type?query=${encode(title)}")["results"]?.jsonArray.orEmpty().map { it.jsonObject }
                }
            }
        return pick(
            results,
            year,
            if (type ==
                "movie"
            ) {
                "release_date"
            } else {
                "first_air_date"
            },
        )?.get("id")?.jsonPrimitive?.intOrNull?.toString()
    }

    private fun get(path: String): String {
        val key = context.setting("apiKey") ?: error("Missing API key")
        val sep = if ('?' in path) '&' else '?'
        val r = context.http.get("$API$path${sep}api_key=${encode(key)}")
        check(r.status == OK) { if (r.status == UNAUTHORIZED) "Invalid API key" else "TMDB HTTP ${r.status}" }
        return r.text
    }

    companion object {
        const val API = "https://api.themoviedb.org"
        const val OK = 200
        const val UNAUTHORIZED = 401

        fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8)

        /** A result with the same year, otherwise ±1; without a year the first (most popular). */
        fun pick(
            results: List<JsonObject>,
            year: Int?,
            dateKey: String,
        ): JsonObject? {
            if (year == null) return results.firstOrNull()

            fun yearOf(o: JsonObject) =
                o[dateKey]
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?.take(4)
                    ?.toIntOrNull()
            return results.firstOrNull { yearOf(it) == year }
                ?: results.firstOrNull { yearOf(it)?.let { y -> kotlin.math.abs(y - year) <= 1 } == true }
        }
    }
}
