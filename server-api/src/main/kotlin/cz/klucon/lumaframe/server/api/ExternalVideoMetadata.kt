/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.net.URI

private const val MAX_TITLE_LENGTH = 300
private const val MAX_IMAGE_LENGTH = 2048
private const val MAX_METADATA_ENTRIES = 40
private const val MAX_ENTRY_LENGTH = 120
internal val vodSeasonRange = 0..999
internal val vodEpisodePositions = 1..100_000
private val httpsPorts = setOf(-1, 443)
private val providerIdPattern = Regex("[A-Za-z0-9._-]{1,120}")
private val textLimits = mapOf("originalTitle" to 300, "plot" to 5000, "certification" to 40)
private val numberRanges = mapOf("year" to 1870..2100, "runtimeMinutes" to 1..1440, "season" to vodSeasonRange, "episode" to 0..9999)
private val imageFields = listOf("image", "backdrop", "logo")
private val listFields = listOf("genres", "countries", "cast", "directors", "languages")
private val videoKinds = setOf("movie", "show", "episode")
private val idPatterns =
    mapOf("imdb" to Regex("tt[0-9]{5,12}"), "tmdb" to Regex("[0-9]{1,12}"), "tvdb" to Regex("[0-9]{1,12}"))

internal fun validProviderId(value: String): Boolean = providerIdPattern.matches(value)

internal fun sanitizeVodTitles(
    value: JsonArray?,
    domains: List<String>,
): JsonArray? = value?.let { JsonArray(it.filterIsInstance<JsonObject>().mapNotNull { entry -> sanitizeVodTitle(entry, domains) }) }

internal fun sanitizeVodEpisodes(
    value: JsonElement?,
    domains: List<String>,
): JsonElement? = if (value is JsonObject) sanitizeVodEpisodePage(value, domains) else sanitizeVodTitles(value as? JsonArray, domains)

private fun sanitizeVodEpisodePage(
    value: JsonObject,
    domains: List<String>,
): JsonObject? {
    val items = sanitizeVodTitles(value["items"] as? JsonArray, domains) ?: return null
    val next = value.vodText("nextPosition")?.toIntOrNull()?.takeIf { it in vodEpisodePositions }
    return JsonObject(
        buildMap {
            put("items", items)
            next?.let { put("nextPosition", JsonPrimitive(it)) }
            if (value.vodText("order") == NEWEST) put("order", JsonPrimitive(NEWEST))
        },
    )
}

internal fun sanitizeVodTitle(
    item: JsonObject,
    domains: List<String>,
): JsonObject? {
    val id = item.vodText("id")?.takeIf(::validVodId)
    val name = item.vodText("title")?.takeIf { it.isNotBlank() }?.take(MAX_TITLE_LENGTH)
    val kind = item.vodText("kind")?.takeIf { it in videoKinds }
    if (id == null || name == null || kind == null) return null
    val fields = mutableMapOf<String, JsonElement>("id" to JsonPrimitive(id), "title" to JsonPrimitive(name), "kind" to JsonPrimitive(kind))
    item.vodText("providerId")?.takeIf(::validProviderId)?.let { fields["providerId"] = JsonPrimitive(it) }
    if ((item["episodePaging"] as? JsonPrimitive)?.booleanOrNull == true) fields["episodePaging"] = JsonPrimitive(true)
    // A title of a higher tier: the web shows it with a lock and does not offer playback.
    if ((item["locked"] as? JsonPrimitive)?.booleanOrNull == true) {
        fields["locked"] = JsonPrimitive(true)
        item
            .vodText("requiredPlan")
            ?.trim()
            ?.takeIf { it.length in 1..MAX_PLAN_LENGTH }
            ?.let { fields["requiredPlan"] = JsonPrimitive(it) }
    }
    fields.putAll(scalarMetadata(item, domains))
    for (field in listFields) {
        val entries = safeList(item[field] as? JsonArray)
        if (entries.isNotEmpty()) fields[field] = JsonArray(entries)
    }
    val ids = safeIds(item["ids"] as? JsonObject)
    if (ids.isNotEmpty()) fields["ids"] = JsonObject(ids)
    val seasons = safeSeasons(item["seasons"] as? JsonArray)
    if (seasons.isNotEmpty()) fields["seasons"] = JsonArray(seasons)
    return JsonObject(fields)
}

private fun safeSeasons(values: JsonArray?): List<JsonObject> =
    values
        .orEmpty()
        .filterIsInstance<JsonObject>()
        .take(MAX_METADATA_ENTRIES)
        .mapNotNull { value ->
            val number = value.vodText("number")?.toIntOrNull()?.takeIf { it in vodSeasonRange }
            val label =
                value
                    .vodText("label")
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?.take(MAX_ENTRY_LENGTH)
            if (number == null ||
                label == null
            ) {
                null
            } else {
                JsonObject(mapOf("number" to JsonPrimitive(number), "label" to JsonPrimitive(label)))
            }
        }.distinctBy { it.vodText("number") }

private fun scalarMetadata(
    item: JsonObject,
    domains: List<String>,
): Map<String, JsonPrimitive> =
    buildMap {
        for ((field, limit) in textLimits) {
            item
                .vodText(field)
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?.let { put(field, JsonPrimitive(it.take(limit))) }
        }
        for (field in imageFields) {
            item.vodText(field)?.takeIf { imageUrl(it, domains) }?.let { put(field, JsonPrimitive(it)) }
        }
        for ((field, range) in numberRanges) {
            item
                .vodText(field)
                ?.toIntOrNull()
                ?.takeIf { it in range }
                ?.let { put(field, JsonPrimitive(it)) }
        }
    }

private fun safeList(values: JsonArray?): List<JsonPrimitive> =
    values
        .orEmpty()
        .filterIsInstance<JsonPrimitive>()
        .filter { it.isString && it.content.isNotBlank() }
        .take(MAX_METADATA_ENTRIES)
        .map { JsonPrimitive(it.content.trim().take(MAX_ENTRY_LENGTH)) }

private fun safeIds(values: JsonObject?): Map<String, JsonPrimitive> =
    idPatterns
        .mapNotNull { (source, pattern) ->
            values?.vodText(source)?.takeIf(pattern::matches)?.let { source to JsonPrimitive(it) }
        }.toMap()

private fun imageUrl(
    value: String,
    domains: List<String>,
): Boolean {
    val uri = value.takeIf { it.length <= MAX_IMAGE_LENGTH }?.let { runCatching { URI(it) }.getOrNull() } ?: return false
    return uri.scheme == "https" && uri.port in httpsPorts && uri.userInfo == null && domains.any { it.equals(uri.host, ignoreCase = true) }
}

private const val MAX_PLAN_LENGTH = 40
