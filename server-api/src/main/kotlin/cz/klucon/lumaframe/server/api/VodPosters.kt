/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.ImageProvider
import cz.klucon.lumaframe.server.extensions.ImageRequest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Video-on-demand title posters from TMDB by ID: the provider (for example Xtream Codes) sends a TMDB ID, but images
 * only from its own servers. The server looks up the poster and background with the TMDB add-on in the background and keeps
 * them in memory; the title gets them on the next load (the detail right away). Without the TMDB add-on enabled nothing is looked up.
 */
internal class VodPosters<S>(
    private val lookup: (S, ImageRequest) -> Pair<String?, String?>?,
) {
    private val log = LoggerFactory.getLogger(VodPosters::class.java)
    private val cache =
        object : LinkedHashMap<String, Pair<String?, String?>>(INITIAL, LOAD, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<String?, String?>>) = size > MAX_CACHED
        }
    private val queued = ConcurrentHashMap.newKeySet<String>()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "lumaframe-vod-posters").apply { isDaemon = true } }

    /** The title with a poster and background from TMDB if the provider did not supply them; [wait] = look up right away (detail). */
    fun fill(
        registry: S,
        title: JsonObject,
        wait: Boolean = false,
    ): JsonObject {
        val request = request(title) ?: return title
        val key = "${request.kind}:${request.ids.getValue("tmdb")}"
        val hit = synchronized(cache) { cache[key] } ?: if (wait) load(registry, key, request) else null
        if (hit == null && !wait) queue(registry, key, request)
        return hit?.let { (poster, backdrop) -> with(title, poster, backdrop) } ?: title
    }

    private fun queue(
        registry: S,
        key: String,
        request: ImageRequest,
    ) {
        if (queued.size < MAX_QUEUED && queued.add(key)) worker.execute { load(registry, key, request) }
    }

    private fun load(
        registry: S,
        key: String,
        request: ImageRequest,
    ): Pair<String?, String?>? =
        try {
            runCatching { lookup(registry, request) }
                .onFailure { log.debug("TMDB poster {}: {}", key, it.message) }
                .getOrNull()
                ?.also { synchronized(cache) { cache[key] = it } }
        } finally {
            queued.remove(key)
        }

    private fun with(
        title: JsonObject,
        poster: String?,
        backdrop: String?,
    ) = JsonObject(
        buildMap {
            putAll(title)
            if (title["image"] == null) poster?.let { put("image", JsonPrimitive(it)) }
            if (title["backdrop"] == null) backdrop?.let { put("backdrop", JsonPrimitive(it)) }
        },
    )

    private fun request(title: JsonObject): ImageRequest? {
        val tmdb = (title["ids"] as? JsonObject)?.vodText("tmdb")
        val kind = vodKind(title.vodText("kind").orEmpty()).takeIf { it == "movie" || it == "series" }
        val missing = title["image"] == null || title["backdrop"] == null
        return if (tmdb == null || kind == null || !missing) {
            null
        } else {
            ImageRequest(kind, title.vodText("title").orEmpty(), (title["year"] as? JsonPrimitive)?.intOrNull, null, mapOf("tmdb" to tmdb))
        }
    }

    private companion object {
        const val INITIAL = 256
        const val LOAD = 0.75f
        const val MAX_CACHED = 20_000
        const val MAX_QUEUED = 2_000
    }
}

/** The poster and background from the enabled TMDB add-on; null = TMDB is not enabled (tried again next time). */
private fun tmdbImages(
    registry: ExtensionRegistry,
    request: ImageRequest,
): Pair<String?, String?>? {
    val (tmdb, context) = registry.active(ImageProvider::class.java, null).firstOrNull { it.first.manifest.id == "tmdb" } ?: return null
    val images = tmdb.images(request, context)
    return images.firstOrNull { it.kind == "poster" }?.url to images.firstOrNull { it.kind == "fanart" }?.url
}

/** Video-on-demand posters shared by all VOD routes. */
internal val VOD_POSTERS = VodPosters(::tmdbImages)
