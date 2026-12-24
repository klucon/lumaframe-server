/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.storage.EpisodeMappingStore
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.LocalEpisode
import cz.klucon.lumaframe.server.storage.ProviderMetadataStore
import cz.klucon.lumaframe.server.storage.RemoteImageStore

/**
 * Manual title identification in the Library manager: search at the provider by name, year
 * or ID, assignment (survives a scan and wins over the NFO) and removal. After assignment the metadata
 * and cast are loaded right away; images from add-ons are downloaded again.
 */
class Identification(
    private val registry: ExtensionRegistry,
    private val store: ProviderMetadataStore,
    private val images: RemoteImageStore,
    private val metadata: ProviderMetadata,
    private val libraries: () -> List<Library>,
    private val onAssigned: () -> Unit = {},
    private val episodes: EpisodeMappingStore? = null,
) {
    /** Add-ons that can search for library items; (id, name). */
    fun providers(itemId: Long): List<Pair<String, String>> = active(itemId).map { it.first.manifest.id to it.first.manifest.name }

    /** Search results; null = the item cannot be identified (not a movie / series, or the add-on is missing). */
    fun search(
        itemId: Long,
        provider: String?,
        query: String,
        year: Int?,
    ): List<SearchHit>? {
        val kind = store.candidate(itemId)?.second?.kind
        val chosen = active(itemId).firstOrNull { provider == null || it.first.manifest.id == provider }
        return if (kind == null || chosen == null) {
            null
        } else {
            registry.call(chosen.first, EventText.of("addon.op.search", "Search: {query}", "query" to query)) {
                chosen.first.search(kind, query.trim(), year, chosen.second)
            }
        }
    }

    /** Assigns a title by its provider ID and loads metadata right away; true = the provider knows the title. */
    fun assign(
        itemId: Long,
        provider: String,
        providerId: String,
    ): Boolean {
        store.assign(itemId, provider, providerId.trim())
        images.forgetItem(itemId)
        val found = metadata.refresh(itemId)
        onAssigned()
        return found
    }

    /**
     * Reloads the title's metadata and images (bulk action): automatic identification by name, year and ID
     * (also for a title previously "not found"), a manual assignment stays. true = the provider knows the title.
     */
    fun reload(itemId: Long): Boolean {
        images.forgetItem(itemId)
        val found = metadata.refresh(itemId)
        onAssigned()
        return found
    }

    /** Removes the manual assignment; the title is looked up again automatically. */
    fun unassign(itemId: Long): Boolean {
        val removed = store.unassign(itemId)
        if (removed) {
            images.forgetItem(itemId)
            metadata.refresh(itemId)
            onAssigned()
        }
        return removed
    }

    /** Series episodes in the folders and seasons at the provider; null = the series is not matched. */
    fun episodes(seriesId: Long): EpisodeOverview? {
        val store = episodes
        val match = store?.seriesMatch(seriesId)
        return if (store == null || match == null) {
            null
        } else {
            val (provider, id) = match
            val chosen = active(seriesId).firstOrNull { it.first.manifest.id == provider }
            val seasons =
                chosen
                    ?.let { (p, ctx) ->
                        registry.call(p, EventText.of("addon.op.seasons", "Series seasons")) { p.seasons(id, ctx) }
                    }.orEmpty()
            EpisodeOverview(provider, id, store.episodes(seriesId), seasons)
        }
    }

    /** Episodes of one season at the provider. */
    fun seasonEpisodes(
        seriesId: Long,
        season: Int,
    ): List<EpisodeInfo>? {
        val (provider, id) = episodes?.seriesMatch(seriesId) ?: return null
        val chosen = active(seriesId).firstOrNull { it.first.manifest.id == provider }
        return chosen?.let { (p, ctx) ->
            registry.call(
                p,
                EventText.of(
                    "addon.op.season-episodes",
                    "Episodes of season {season}",
                    "season" to season,
                ),
            ) { p.seasonEpisodes(id, season, ctx) }
        }
    }

    /** Manually assigns an episode (season, episode, optionally the last episode of a range) and loads the series metadata right away. */
    fun mapEpisode(
        itemId: Long,
        season: Int,
        episode: Int,
        episodeEnd: Int?,
    ): Boolean {
        val series = episodes?.set(itemId, season, episode, episodeEnd) ?: return false
        metadata.refresh(series)
        return true
    }

    /** Removes the manual episode assignment (back to the numbers from the file). */
    fun unmapEpisode(itemId: Long): Boolean {
        val series = episodes?.clear(itemId) ?: return false
        metadata.refresh(series)
        return true
    }

    private fun active(itemId: Long): List<Pair<MetadataProvider, ExtensionContext>> {
        val libraryId = store.candidate(itemId)?.first
        val library = libraries().firstOrNull { it.id == libraryId }
        return if (library ==
            null
        ) {
            emptyList()
        } else {
            registry.active(MetadataProvider::class.java, library).filter { (p, ctx) -> p.metadataEnabled(ctx) }
        }
    }
}

/** Series episodes in the folders and seasons at the provider. */
data class EpisodeOverview(
    val provider: String,
    val providerId: String,
    val local: List<LocalEpisode>,
    val seasons: List<SeasonInfo>,
)
