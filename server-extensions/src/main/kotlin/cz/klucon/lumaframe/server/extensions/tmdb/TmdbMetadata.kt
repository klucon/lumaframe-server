/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.tmdb

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Converting TMDB responses to the server's metadata fields. */
internal object TmdbMetadata {
    private fun text(
        o: JsonObject,
        key: String,
    ) = TmdbJson.text(o, key)

    private fun str(value: String?) = TmdbJson.str(value)

    /** TMDB genre IDs (movies and series) → the server's canonical keys. */
    private val GENRES =
        mapOf(
            28 to "action",
            12 to "adventure",
            16 to "animation",
            35 to "comedy",
            80 to "crime",
            99 to "documentary",
            18 to "drama",
            10751 to "family",
            14 to "fantasy",
            36 to "history",
            27 to "horror",
            10402 to "music",
            9648 to "mystery",
            10749 to "romance",
            878 to "science-fiction",
            10770 to "tv-movie",
            53 to "thriller",
            10752 to "war",
            37 to "western",
            10759 to "action-adventure",
            10762 to "kids",
            10763 to "news",
            10764 to "reality",
            10765 to "sci-fi-fantasy",
            10766 to "soap",
            10767 to "talk",
            10768 to "war-politics",
        )

    /** A placeholder episode title without a translation ("Epizoda 5", "Episode 5"). */
    private val PLACEHOLDER = Regex("""^(Epizoda|Epizóda|Episode|Díl|Folge|Odcinek|Epizód)\s+\d+$""", RegexOption.IGNORE_CASE)

    /** A movie or series; [fallback] is the English response for missing texts. */
    fun title(
        o: JsonObject,
        fallback: JsonObject?,
        type: String,
        country: String,
        language: String = "cs",
    ): Map<String, JsonElement> {
        val movie = type == "movie"
        val premiered = text(o, if (movie) "release_date" else "first_air_date")
        val genres = o["genres"]?.jsonArray.orEmpty().map { it.jsonObject }
        return buildMap {
            put("title", str(text(o, if (movie) "title" else "name")))
            put("originalTitle", str(text(o, if (movie) "original_title" else "original_name")))
            put("plot", str(text(o, "overview") ?: fallback?.let { text(it, "overview") }))
            put("tagline", str(text(o, "tagline") ?: fallback?.let { text(it, "tagline") }))
            put("premiered", str(premiered))
            put("year", premiered?.take(4)?.toIntOrNull()?.let(::JsonPrimitive))
            put("runtime", runtime(o, movie)?.let(::JsonPrimitive))
            put("rating", rating(o))
            put("genres", TmdbJson.names(genres).takeIf { it.isNotEmpty() }?.let { JsonArray(it.map(::JsonPrimitive)) })
            put("genreKeys", genreKeys(genres))
            put("studios", TmdbJson.list(o, if (movie) "production_companies" else "networks"))
            put("countries", countries(o, language))
            put("collection", str(o["belongs_to_collection"]?.let { it as? JsonObject }?.let { text(it, "name") }))
            put(
                "collectionId",
                (o["belongs_to_collection"] as? JsonObject)
                    ?.get("id")
                    ?.jsonPrimitive
                    ?.intOrNull
                    ?.let { JsonPrimitive(it.toString()) },
            )
            put("certification", str(if (movie) TmdbJson.movieCertification(o, country) else TmdbJson.tvCertification(o, country)))
        }.filterValues { it != null }.mapValues { it.value!! }
    }

    /** Production countries in the metadata language by ISO 3166-1 code ("United States", "Czechia"); without a code the TMDB name. */
    private fun countries(
        o: JsonObject,
        language: String,
    ): JsonArray? {
        val locale = java.util.Locale.forLanguageTag(language)
        val names =
            o["production_countries"]?.jsonArray.orEmpty().map { it.jsonObject }.mapNotNull { c ->
                text(c, "iso_3166_1")
                    ?.let {
                        java.util.Locale
                            .of("", it)
                            .getDisplayCountry(locale)
                    }?.takeIf { it.isNotBlank() && it.length > 2 }
                    ?: text(c, "name")
            }
        return names.distinct().takeIf { it.isNotEmpty() }?.let { JsonArray(it.map(::JsonPrimitive)) }
    }

    /** A season and its episodes from /tv/{id}/season/{n}; [fallback] in English. */
    fun season(
        o: JsonObject,
        fallback: JsonObject?,
    ): Pair<Map<String, JsonElement>, Map<Int, Map<String, JsonElement>>> {
        val en =
            fallback
                ?.get("episodes")
                ?.jsonArray
                .orEmpty()
                .map { it.jsonObject }
                .associateBy { number(it) }
        val episodes =
            o["episodes"]
                ?.jsonArray
                .orEmpty()
                .map { it.jsonObject }
                .mapNotNull { e ->
                    number(e)?.let { n -> n to episode(e, en[n]) }
                }.toMap()
        val air = text(o, "air_date")
        val fields =
            mapOf(
                "title" to str(text(o, "name")?.takeUnless { PLACEHOLDER.matches(it) }),
                "plot" to str(text(o, "overview") ?: fallback?.let { text(it, "overview") }),
                "premiered" to str(air),
                "year" to air?.take(4)?.toIntOrNull()?.let(::JsonPrimitive),
            ).filterValues { it != null }.mapValues { it.value!! }
        return fields to episodes
    }

    /** Does the season need an English fallback? (a missing description or episode titles) */
    fun needsFallback(o: JsonObject): Boolean =
        o["episodes"]?.jsonArray.orEmpty().map { it.jsonObject }.any { e ->
            text(e, "overview") == null || text(e, "name")?.let { PLACEHOLDER.matches(it) } != false
        }

    private fun episode(
        e: JsonObject,
        en: JsonObject?,
    ): Map<String, JsonElement> {
        val own = text(e, "name")?.takeUnless { PLACEHOLDER.matches(it) }
        val air = text(e, "air_date")
        return mapOf(
            "title" to str(own ?: en?.let { text(it, "name") }?.takeUnless { PLACEHOLDER.matches(it) }),
            "plot" to str(text(e, "overview") ?: en?.let { text(it, "overview") }),
            "premiered" to str(air),
            "year" to air?.take(4)?.toIntOrNull()?.let(::JsonPrimitive),
            "runtime" to
                e["runtime"]
                    ?.jsonPrimitive
                    ?.intOrNull
                    ?.takeIf { it > 0 }
                    ?.let(::JsonPrimitive),
            "rating" to rating(e),
        ).filterValues { it != null }.mapValues { it.value!! }
    }

    private fun number(e: JsonObject) = e["episode_number"]?.jsonPrimitive?.intOrNull

    private fun runtime(
        o: JsonObject,
        movie: Boolean,
    ): Int? =
        if (movie) {
            o["runtime"]?.jsonPrimitive?.intOrNull
        } else {
            o["episode_run_time"]
                ?.jsonArray
                ?.firstOrNull()
                ?.jsonPrimitive
                ?.intOrNull
        }?.takeIf { it > 0 }

    private fun rating(o: JsonObject): JsonPrimitive? {
        val votes = o["vote_count"]?.jsonPrimitive?.intOrNull ?: 0
        val value = o["vote_average"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        return if (votes > 0 && value > 0) JsonPrimitive(Math.round(value * TENTHS) / TENTHS) else null
    }

    private fun genreKeys(genres: List<JsonObject>): JsonObject? =
        genres
            .mapNotNull { g ->
                val key = g["id"]?.jsonPrimitive?.intOrNull?.let(GENRES::get)
                val name = text(g, "name")
                if (key != null && name != null) key to JsonPrimitive(name) else null
            }.takeIf { it.isNotEmpty() }
            ?.let { JsonObject(it.toMap()) }

    private const val TENTHS = 10.0
}
