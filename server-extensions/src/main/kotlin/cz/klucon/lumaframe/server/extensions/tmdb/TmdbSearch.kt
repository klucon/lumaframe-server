/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.tmdb

import cz.klucon.lumaframe.server.extensions.EpisodeInfo
import cz.klucon.lumaframe.server.extensions.SearchHit
import cz.klucon.lumaframe.server.extensions.SeasonInfo
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Title search on TMDB for manual identification: name and year, TMDB ID, IMDb ID (tt…) or TVDB ID (tvdb:number). */
internal object TmdbSearch {
    private const val POSTER = "https://image.tmdb.org/t/p/w154"
    private const val LIMIT = 12
    private val IMDB = Regex("^tt\\d+$")
    private val TMDB_ID = Regex("^\\d+$")

    /** A plain number is a TMDB ID, so a TVDB ID has a prefix. TMDB knows series by it. */
    private val TVDB = Regex("^tvdb(?:id)?\\s*[:=-]?\\s*(\\d+)$", RegexOption.IGNORE_CASE)

    fun search(
        client: TmdbClient,
        type: String,
        query: String,
        year: Int?,
        language: String,
    ): List<SearchHit> =
        when {
            query.matches(IMDB) -> byExternalId(client, type, query, "imdb_id", language)
            query.matches(TVDB) -> byExternalId(client, type, TVDB.find(query)!!.groupValues[1], "tvdb_id", language)
            query.matches(TMDB_ID) -> runCatching { listOf(client.obj("/3/$type/$query?language=$language")) }.getOrDefault(emptyList())
            // Nothing with the year? Try without it (the year in the folder may be the disc release year or that of another season).
            else ->
                byTitle(client, type, query, year, language).ifEmpty {
                    if (year ==
                        null
                    ) {
                        emptyList()
                    } else {
                        byTitle(client, type, query, null, language)
                    }
                }
        }.take(LIMIT).mapNotNull(::hit)

    /** Series seasons (/tv/{id}). */
    fun seasons(
        client: TmdbClient,
        id: String,
        language: String,
    ): List<SeasonInfo> =
        if (!id.matches(TMDB_ID)) {
            emptyList()
        } else {
            client.obj("/3/tv/$id?language=$language")["seasons"]?.jsonArray.orEmpty().map { it.jsonObject }.mapNotNull { s ->
                s["season_number"]?.jsonPrimitive?.intOrNull?.let { n ->
                    SeasonInfo(n, TmdbJson.text(s, "name"), s["episode_count"]?.jsonPrimitive?.intOrNull ?: 0)
                }
            }
        }

    /** Season episodes (/tv/{id}/season/{n}). */
    fun episodes(
        client: TmdbClient,
        id: String,
        season: Int,
        language: String,
    ): List<EpisodeInfo> =
        if (!id.matches(TMDB_ID)) {
            emptyList()
        } else {
            val list = client.obj("/3/tv/$id/season/$season?language=$language")["episodes"]?.jsonArray.orEmpty()
            list.map { it.jsonObject }.mapNotNull { e ->
                e["episode_number"]?.jsonPrimitive?.intOrNull?.let { n ->
                    EpisodeInfo(n, TmdbJson.text(e, "name"), TmdbJson.text(e, "air_date"))
                }
            }
        }

    private fun byExternalId(
        client: TmdbClient,
        type: String,
        id: String,
        source: String,
        language: String,
    ): List<JsonObject> =
        client
            .obj("/3/find/$id?external_source=$source&language=$language")["${type}_results"]
            ?.jsonArray
            .orEmpty()
            .map { it.jsonObject }

    private fun byTitle(
        client: TmdbClient,
        type: String,
        query: String,
        year: Int?,
        language: String,
    ): List<JsonObject> {
        val yearParam = year?.let { if (type == "movie") "&year=$it" else "&first_air_date_year=$it" }.orEmpty()
        return client
            .obj("/3/search/$type?query=${TmdbClient.encode(query)}$yearParam&language=$language")["results"]
            ?.jsonArray
            .orEmpty()
            .map { it.jsonObject }
    }

    private fun hit(o: JsonObject): SearchHit? {
        val id = o["id"]?.jsonPrimitive?.intOrNull
        val title = TmdbJson.text(o, "title") ?: TmdbJson.text(o, "name")
        val date = TmdbJson.text(o, "release_date") ?: TmdbJson.text(o, "first_air_date")
        return if (id == null || title == null) {
            null
        } else {
            SearchHit(
                id.toString(),
                title,
                (TmdbJson.text(o, "original_title") ?: TmdbJson.text(o, "original_name"))?.takeIf { it != title },
                date?.take(4)?.toIntOrNull(),
                TmdbJson.text(o, "overview"),
                TmdbJson.text(o, "poster_path")?.let { POSTER + it },
            )
        }
    }
}
