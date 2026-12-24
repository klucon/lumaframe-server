/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import cz.klucon.lumaframe.server.storage.LiveProgramme
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.net.URI
import java.time.Instant

private const val MAX_TITLE = 200
private const val MAX_DESCRIPTION = 4_000
private const val MAX_SHORT = 100
private const val HTTPS_PORT = 443
private val YEARS = 1870..2100

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

/**
 * A programme from a guide the add-on provides itself (the `guide` action): `start`/`stop` in ISO 8601 (UTC), `title`
 * and optionally `description`, `subtitle`, `category`, `episode`, `year`. A programme outside the window [from]–[to] = null.
 */
internal fun guideProgramme(
    json: JsonObject,
    epgId: String,
    from: Instant,
    to: Instant,
): LiveProgramme? {
    val start = json.text("start")?.let { runCatching { Instant.parse(it) }.getOrNull() }
    val stop = json.text("stop")?.let { runCatching { Instant.parse(it) }.getOrNull() }
    val title =
        json
            .text("title")
            ?.trim()
            ?.take(MAX_TITLE)
            ?.ifEmpty { null }
    val valid = start != null && stop != null && title != null && stop.isAfter(start) && stop.isAfter(from) && !start.isAfter(to)
    return if (!valid) {
        null
    } else {
        LiveProgramme(
            epgId,
            start,
            stop,
            title,
            json.text("description")?.take(MAX_DESCRIPTION)?.ifEmpty { null },
            subtitle = json.text("subtitle")?.take(MAX_TITLE)?.ifEmpty { null },
            category = json.text("category")?.take(MAX_SHORT)?.ifEmpty { null },
            episode = json.text("episode")?.take(MAX_SHORT)?.ifEmpty { null },
            year = (json["year"] as? JsonPrimitive)?.intOrNull?.takeIf { it in YEARS },
        )
    }
}

/** A stream on an HTTPS domain (port 443, without user name and password) listed exactly in the add-on's signed manifest. */
internal fun onManifestDomain(
    url: String,
    domains: List<String>,
): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    return uri.scheme == "https" && uri.userInfo == null && uri.port in setOf(-1, HTTPS_PORT) && uri.host?.lowercase() in domains
}
