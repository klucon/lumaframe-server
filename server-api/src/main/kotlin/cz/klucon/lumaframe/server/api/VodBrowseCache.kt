/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * The video-on-demand catalog (`browse`) in memory: the add-on verifies the sign-in and downloads category pages
 * on every load (seconds). A fresh catalog is returned right away; an older one is also returned right away and refreshed
 * in the background, so the VOD library opens instantly. Errors and an empty catalog are not stored (the next request
 * tries the add-on again).
 */
class VodBrowseCache(
    private val freshMillis: Long = FRESH_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = LoggerFactory.getLogger(VodBrowseCache::class.java)
    private val entries = ConcurrentHashMap<String, Pair<Long, JsonElement>>()
    private val refreshing = ConcurrentHashMap.newKeySet<String>()
    private val background = Executors.newSingleThreadExecutor { r -> Thread(r, "lumaframe-vod-browse").apply { isDaemon = true } }

    fun get(
        addonId: String,
        load: () -> JsonElement?,
    ): JsonElement? {
        val cached = entries[addonId] ?: return load()?.also { store(addonId, it) }
        if (clock() - cached.first >= freshMillis && refreshing.add(addonId)) {
            background.execute {
                runCatching { load()?.let { store(addonId, it) } }
                    .onFailure { log.debug("Refreshing catalog {} failed: {}", addonId, it.message) }
                refreshing.remove(addonId)
            }
        }
        return cached.second
    }

    private fun store(
        addonId: String,
        catalog: JsonElement,
    ) {
        // An empty catalog is usually a provider outage; the older full catalog stays.
        if ((catalog as? JsonArray)?.isEmpty() != true) entries[addonId] = clock() to catalog
    }

    fun forget(addonId: String) {
        entries.remove(addonId)
    }

    private companion object {
        const val FRESH_MILLIS = 15 * 60_000L
    }
}
