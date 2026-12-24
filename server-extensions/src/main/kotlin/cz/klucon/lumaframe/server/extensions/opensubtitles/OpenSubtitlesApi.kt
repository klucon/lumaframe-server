/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.opensubtitles

import cz.klucon.lumaframe.server.extensions.SubtitleHit
import cz.klucon.lumaframe.server.extensions.SubtitleRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URLEncoder

/** A subtitle download link and how many downloads remain today. */
internal data class DownloadLink(
    val link: String,
    val remaining: Int?,
)

/**
 * The OpenSubtitles.com REST API v1 without network: the search query and response parsing. Query parameters are sorted
 * alphabetically and in lower case, as the API recommends (otherwise it redirects).
 */
internal object OpenSubtitlesApi {
    private val json = Json { ignoreUnknownKeys = true }

    /** The "exclude / include / only" choice for hearing-impaired and forced subtitles (foreign-language passages only). */
    val CHOICES = listOf("exclude", "include", "only")

    fun searchQuery(
        request: SubtitleRequest,
        languages: List<String>,
        sdh: String,
        forced: String,
    ): String {
        val params = sortedMapOf<String, String>()
        params["languages"] = languages.map { it.lowercase() }.sorted().joinToString(",")
        params["hearing_impaired"] = sdh.takeIf { it in CHOICES } ?: "include"
        params["foreign_parts_only"] = forced.takeIf { it in CHOICES } ?: "include"
        request.hash?.let { params["moviehash"] = it.lowercase() }
        params += identity(request)
        // The comma between languages stays unencoded (as the API expects).
        return "subtitles?" +
            params.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, Charsets.UTF_8).replace("%2C", ",")}" }
    }

    /** Movie ID (for an episode the series ID with season and episode); without an ID, title and year. */
    private fun identity(request: SubtitleRequest): Map<String, String> {
        val tmdb = request.ids["tmdb"]?.filter(Char::isDigit)?.ifEmpty { null }
        val imdb =
            request.ids["imdb"]
                ?.filter(Char::isDigit)
                ?.trimStart('0')
                ?.ifEmpty { null }
        val id = tmdb?.let { "tmdb_id" to it } ?: imdb?.let { "imdb_id" to it }
        val episode = request.kind == "episode" && request.season != null && request.episode != null
        return when {
            id == null -> mapOf("query" to request.title.lowercase()) + listOfNotNull(request.year?.let { "year" to it.toString() })
            episode ->
                mapOf(
                    "parent_${id.first}" to id.second,
                    "season_number" to "${request.season}",
                    "episode_number" to "${request.episode}",
                )
            else -> mapOf(id)
        }
    }

    /** One result per subtitle file; first a hash match, then language order and download count. */
    fun hits(
        text: String,
        languages: List<String>,
    ): List<SubtitleHit> {
        val data = json.parseToJsonElement(text).jsonObject["data"] as? JsonArray ?: return emptyList()
        val order = languages.map { it.lowercase() }
        return data
            .mapNotNull { it as? JsonObject }
            .flatMap { row ->
                val a = row["attributes"]?.jsonObject ?: return@flatMap emptyList()
                val files = a["files"]?.jsonArray.orEmpty().mapNotNull { it as? JsonObject }
                // Subtitles for several CDs (movie parts) are not offered – they do not fit one video file.
                if (files.size != 1) return@flatMap emptyList()
                val file = files.single()
                val id = file["file_id"]?.jsonPrimitive?.longOrNull ?: return@flatMap emptyList()
                listOf(
                    SubtitleHit(
                        id.toString(),
                        a.text("language")?.lowercase() ?: "?",
                        a.text("release") ?: file.text("file_name") ?: id.toString(),
                        a["download_count"]?.jsonPrimitive?.intOrNull ?: 0,
                        a.flag("moviehash_match"),
                        a.flag("foreign_parts_only"),
                        a.flag("hearing_impaired"),
                    ),
                )
            }.distinctBy { it.id }
            .sortedWith(
                compareByDescending<SubtitleHit> { it.hashMatch }
                    .thenBy { order.indexOf(it.language).let { i -> if (i < 0) order.size else i } }
                    .thenByDescending { it.downloads },
            )
    }

    fun downloadLink(text: String): DownloadLink {
        val o = json.parseToJsonElement(text).jsonObject
        val link = o.text("link") ?: error(o.text("message") ?: "OpenSubtitles returned no download link")
        return DownloadLink(link, o["remaining"]?.jsonPrimitive?.intOrNull)
    }

    /** Token and API address for the signed-in user (VIP has its own). */
    fun login(text: String): Pair<String, String?> {
        val o = json.parseToJsonElement(text).jsonObject
        return (o.text("token") ?: error(o.text("message") ?: "Sign-in failed")) to o.text("base_url")
    }

    /** A message for an HTTP error; the service's message (for example about the download limit) wins. */
    fun problem(
        status: Int,
        body: String,
    ): String {
        val message = runCatching { json.parseToJsonElement(body).jsonObject.text("message") }.getOrNull()
        return when (status) {
            UNAUTHORIZED -> "Invalid API key or credentials"
            NOT_ACCEPTABLE -> message ?: "The daily download limit is used up"
            TOO_MANY -> "Too many requests, try again shortly"
            else -> message ?: "OpenSubtitles HTTP $status"
        }
    }

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.flag(key: String) = this[key]?.jsonPrimitive?.booleanOrNull == true

    private const val UNAUTHORIZED = 401
    private const val NOT_ACCEPTABLE = 406
    private const val TOO_MANY = 429
}
