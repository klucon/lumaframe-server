/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.net.URI

private const val MAX_AD_BREAKS = 24
private const val MAX_AD_SECONDS = 86_400
private const val MAX_TAG_LENGTH = 8192
private val httpsPorts = setOf(-1, 443)

// Position 0 is a preroll, -1 is a postroll and other values are seconds into the title.
internal fun sanitizeVodAdBreaks(
    value: JsonElement,
    domains: List<String>,
): JsonArray? =
    (value as? JsonArray)?.takeIf { it.size in 1..MAX_AD_BREAKS }?.let { breaks ->
        JsonArray(breaks.map { sanitizeVodAdBreak(it, domains) ?: return null })
    }

private fun sanitizeVodAdBreak(
    value: JsonElement,
    domains: List<String>,
): JsonObject? {
    val item = value as? JsonObject
    val position = (item?.get("position") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    val url = (item?.get("url") as? JsonPrimitive)?.takeIf { it.isString }?.content
    val validUrl = url?.takeIf { validTagUrl(it, domains) }
    return if (position == null || position !in -1..MAX_AD_SECONDS || validUrl == null) {
        null
    } else {
        JsonObject(mapOf("position" to JsonPrimitive(position), "url" to JsonPrimitive(validUrl)))
    }
}

private fun validTagUrl(
    url: String,
    domains: List<String>,
): Boolean {
    val uri = url.takeIf { it.length <= MAX_TAG_LENGTH }?.let { runCatching { URI(it) }.getOrNull() } ?: return false
    return uri.scheme == "https" &&
        uri.port in httpsPorts &&
        uri.userInfo == null &&
        uri.fragment == null &&
        domains.any { it.equals(uri.host, ignoreCase = true) }
}
