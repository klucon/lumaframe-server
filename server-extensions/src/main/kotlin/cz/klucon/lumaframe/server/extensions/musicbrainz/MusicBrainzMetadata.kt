/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.musicbrainz

import cz.klucon.lumaframe.server.extensions.MetadataRequest
import cz.klucon.lumaframe.server.extensions.MetadataResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.util.Locale

/**
 * Music metadata from MusicBrainz: artist (country, genres) and album (first release date, genres) and the Wikidata ID
 * for the Wikipedia enrichment add-on. [get] returns the response body, or null for 404 (the caller limits requests).
 */
internal class MusicBrainzMetadata(
    private val get: (String) -> String?,
    private val minScore: Int,
    private val language: String,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun metadata(request: MetadataRequest): MetadataResult? =
        when (request.kind) {
            "artist" -> artist(request)
            "album" -> album(request)
            else -> null
        }

    private fun artist(request: MetadataRequest): MetadataResult? {
        val id =
            request.ids["musicbrainz"]
                ?: search("artist", "artist:\"${escape(request.title)}\"", "artists")
                    .filter { it.score >= minScore }
                    .sortedByDescending { same(it.name, request.title) }
                    .firstOrNull()
                    ?.id
        val o = id?.let { lookup("artist", it) } ?: return null
        val country = o.str("country")?.let(::countryName)
        val countries = listOfNotNull(country?.let { "countries" to JsonArray(listOf(JsonPrimitive(it))) })
        return MetadataResult(o.str("id") ?: id.orEmpty(), common(o) + countries)
    }

    private fun album(request: MetadataRequest): MetadataResult? {
        val query =
            listOfNotNull(
                "releasegroup:\"${escape(request.title)}\"",
                request.creator?.let { "artist:\"${escape(it)}\"" },
            ).joinToString(" AND ")
        val id =
            request.ids["musicbrainz"]
                ?: search("release-group", query, "release-groups")
                    .filter { it.score >= minScore }
                    .sortedWith(compareByDescending<Hit> { request.year != null && it.year == request.year }.thenByDescending { it.score })
                    .firstOrNull()
                    ?.id
        val o = id?.let { lookup("release-group", it) } ?: return null
        val date = o.str("first-release-date")?.takeIf { it.isNotBlank() }
        val dated =
            listOfNotNull(
                date?.takeIf { it.length == FULL_DATE }?.let { "premiered" to JsonPrimitive(it) },
                date?.take(YEAR_DIGITS)?.toIntOrNull()?.let { "year" to JsonPrimitive(it) },
            )
        return MetadataResult(o.str("id") ?: id.orEmpty(), common(o) + dated)
    }

    /** Genres (at most 5 by votes) and the Wikidata ID from the record's links. */
    private fun common(o: JsonObject): Map<String, JsonElement> {
        val genres =
            (o["genres"] as? JsonArray)
                .orEmpty()
                .mapNotNull { it as? JsonObject }
                .sortedByDescending { it["count"]?.jsonPrimitive?.intOrNull ?: 0 }
                .mapNotNull { it.str("name") }
                .distinct()
                .take(MAX_GENRES)
        val wikidata =
            (o["relations"] as? JsonArray)
                .orEmpty()
                .mapNotNull { it as? JsonObject }
                .filter { it.str("type") == "wikidata" }
                .firstNotNullOfOrNull { rel -> (rel["url"] as? JsonObject)?.str("resource")?.let { QID.find(it)?.value } }
        return buildMap {
            if (genres.isNotEmpty()) {
                put("genres", JsonArray(genres.map(::JsonPrimitive)))
                put("genreKeys", JsonObject(genres.associate { key(it) to JsonPrimitive(it) }))
            }
            wikidata?.let { put("wikidata", JsonPrimitive(it)) }
        }
    }

    private fun search(
        entity: String,
        query: String,
        listKey: String,
    ): List<Hit> {
        val body = get("$API$entity?query=${URLEncoder.encode(query, Charsets.UTF_8)}&limit=$LIMIT&fmt=json") ?: return emptyList()
        return json
            .parseToJsonElement(body)
            .jsonObject[listKey]
            ?.jsonArray
            .orEmpty()
            .mapNotNull { it as? JsonObject }
            .mapNotNull { o ->
                val id = o.str("id") ?: return@mapNotNull null
                Hit(
                    id,
                    o.str("name") ?: o.str("title").orEmpty(),
                    o["score"]?.jsonPrimitive?.intOrNull ?: 0,
                    o.str("first-release-date")?.take(YEAR_DIGITS)?.toIntOrNull(),
                )
            }
    }

    private fun lookup(
        entity: String,
        id: String,
    ): JsonObject? =
        get("$API$entity/${URLEncoder.encode(id, Charsets.UTF_8)}?inc=url-rels+genres&fmt=json")?.let {
            json.parseToJsonElement(it).jsonObject
        }

    private fun countryName(code: String): String? =
        Locale
            .of("", code)
            .getDisplayCountry(Locale.forLanguageTag(language))
            .takeIf { code.length == 2 && it.isNotBlank() && it.length > 2 }

    private data class Hit(
        val id: String,
        val name: String,
        val score: Int,
        val year: Int?,
    )

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.contentOrNull

    companion object {
        private const val API = "https://musicbrainz.org/ws/2/"
        private const val LIMIT = 5
        private const val MAX_GENRES = 5
        private const val YEAR_DIGITS = 4
        private const val FULL_DATE = 10
        private val QID = Regex("Q\\d+$")
        private val LUCENE = Regex("""([+\-&|!(){}\[\]^"~*?:\\/])""")

        fun escape(text: String) = text.replace(LUCENE, "\\\\$1")

        /** A name match ignoring letter case and edge spaces. */
        fun same(
            a: String,
            b: String,
        ) = a.trim().equals(b.trim(), ignoreCase = true)

        /** Genre key: lower case, spaces and slashes as a hyphen ("pop rock" → "pop-rock"). */
        fun key(genre: String) = genre.lowercase().trim().replace(Regex("[\\s/]+"), "-")
    }
}
