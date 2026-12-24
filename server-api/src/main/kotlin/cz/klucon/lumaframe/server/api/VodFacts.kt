/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.MetadataProvider
import cz.klucon.lumaframe.server.extensions.MetadataRequest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.slf4j.LoggerFactory

/**
 * The title in the metadata language and the real duration of a video-on-demand title from TMDB by ID: file providers (Xtream
 * Codes) send only the title in their language and a duration read from the file, which is often nonsense. Only for the title detail.
 */
internal class VodFacts<S>(
    private val lookup: (S, MetadataRequest) -> Map<String, JsonElement>?,
) {
    private val log = LoggerFactory.getLogger(VodFacts::class.java)
    private val cache =
        object : LinkedHashMap<String, Map<String, JsonElement>>(INITIAL, LOAD, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, JsonElement>>) = size > MAX_CACHED
        }

    fun fill(
        registry: S,
        title: JsonObject,
    ): JsonObject {
        val tmdb = (title["ids"] as? JsonObject)?.vodText("tmdb")
        val kind = vodKind(title.vodText("kind").orEmpty()).takeIf { it == "movie" || it == "series" }
        if (tmdb == null || kind == null) return title
        val key = "$kind:$tmdb"
        val facts = synchronized(cache) { cache[key] } ?: load(registry, key, title, MetadataRequest(kind, "", null, mapOf("tmdb" to tmdb)))
        return facts?.let { merge(title, it) } ?: title
    }

    private fun load(
        registry: S,
        key: String,
        title: JsonObject,
        request: MetadataRequest,
    ): Map<String, JsonElement>? =
        runCatching { lookup(registry, request.copy(title = title.vodText("title").orEmpty())) }
            .onFailure { log.debug("TMDB details {}: {}", key, it.message) }
            .getOrNull()
            ?.also { synchronized(cache) { cache[key] = it } }

    private fun merge(
        title: JsonObject,
        facts: Map<String, JsonElement>,
    ): JsonObject {
        val own = title.vodText("title")
        val name = facts.text("title")
        val original = facts.text("originalTitle") ?: title.vodText("originalTitle") ?: own
        val minutes = (facts["runtime"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
        return JsonObject(
            buildMap {
                putAll(title)
                if (name != null && name != own) {
                    put("title", JsonPrimitive(name))
                    original?.takeIf { it != name }?.let { put("originalTitle", JsonPrimitive(it)) }
                }
                minutes?.let { put("runtimeMinutes", JsonPrimitive(it)) }
            },
        )
    }

    private fun Map<String, JsonElement>.text(key: String) = JsonObject(this).vodText(key)?.trim()?.ifEmpty { null }

    private companion object {
        const val INITIAL = 64
        const val LOAD = 0.75f
        const val MAX_CACHED = 2_000
    }
}

/** Data from the enabled TMDB add-on; null = not enabled (tried again next time). */
private fun tmdbFacts(
    registry: ExtensionRegistry,
    request: MetadataRequest,
): Map<String, JsonElement>? {
    val (tmdb, context) = registry.active(MetadataProvider::class.java, null).firstOrNull { it.first.manifest.id == "tmdb" } ?: return null
    return tmdb.metadata(request, context)?.fields
}

internal val VOD_FACTS = VodFacts(::tmdbFacts)
