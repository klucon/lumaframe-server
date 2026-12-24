/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.storage.CheckFinding
import cz.klucon.lumaframe.server.storage.CheckQueries
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.HealthQueries
import cz.klucon.lumaframe.server.storage.IgnoreStore
import cz.klucon.lumaframe.server.storage.SeriesEpisodes
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/** A check result: the finding and whether it is marked "ignore". */
data class CheckReport(
    val findings: List<Pair<CheckFinding, Boolean>>,
)

/**
 * Library check in the Media manager: health check, duplicates, multiple files, missing backgrounds,
 * titles not found, a year different from the provider and missing series episodes (aired only, according to the add-on).
 * Deletes and moves nothing – it only reports.
 */
class LibraryCheck(
    private val registry: ExtensionRegistry,
    private val checks: CheckQueries,
    private val health: HealthQueries,
    private val ignores: IgnoreStore,
    private val libraries: () -> List<Library>,
    private val today: () -> LocalDate = LocalDate::now,
) {
    /** Missing series episodes: series id → (time, findings). */
    private val cache = ConcurrentHashMap<Long, Pair<Long, List<CheckFinding>>>()

    /** null = the library does not exist. */
    fun run(
        libraryId: Long,
        refresh: Boolean = false,
    ): CheckReport? {
        val library = libraries().firstOrNull { it.id == libraryId } ?: return null
        val fromHealth =
            health.health(libraryId).problems.map {
                CheckFinding(it.code, it.itemId?.toString() ?: it.path, it.itemId, it.title, it.path, it.detail)
            }
        val all = fromHealth + checks.findings(libraryId) + missingEpisodes(library, refresh)
        val ignored = ignores.list(libraryId)
        return CheckReport(all.map { it to ((it.code to it.key) in ignored) })
    }

    fun ignore(
        libraryId: Long,
        code: String,
        key: String,
        ignored: Boolean,
    ) = ignores.set(libraryId, code, key, ignored)

    private fun missingEpisodes(
        library: Library,
        refresh: Boolean,
    ): List<CheckFinding> {
        val providers = registry.active(MetadataProvider::class.java, library).associateBy { it.first.manifest.id }
        val now = System.currentTimeMillis()
        return checks.series(library.id).flatMap { s ->
            val cached = cache[s.seriesId]?.takeIf { !refresh && now - it.first < CACHE_MS }?.second
            cached ?: providers[s.provider]
                ?.let { (p, ctx) ->
                    registry
                        .call(
                            p,
                            EventText.of("addon.op.episode-check", "Episode check: {title}", "title" to s.title),
                        ) { missing(s, p, ctx) }
                        ?.also {
                            cache[s.seriesId] =
                                now to it
                        }
                }.orEmpty()
        }
    }

    /** Episodes of seasons (without specials) that have already aired and are not in the folders; one finding per season. */
    private fun missing(
        s: SeriesEpisodes,
        provider: MetadataProvider,
        context: ExtensionContext,
    ): List<CheckFinding> {
        val day = today().toString()
        return provider.seasons(s.providerId, context).filter { it.number > 0 && it.episodes > 0 }.mapNotNull { season ->
            val aired =
                provider
                    .seasonEpisodes(s.providerId, season.number, context)
                    .filter { it.airDate != null && it.airDate <= day }
                    .map { it.number }
            val absent = aired.filter { (season.number to it) !in s.present }
            if (absent.isEmpty()) {
                null
            } else {
                val whole = absent.size == aired.size
                CheckFinding(
                    "missing-episodes",
                    "${s.seriesId}:S${season.number}",
                    s.seriesId,
                    s.title,
                    s.path,
                    "S%02d|%d|%d|%s".format(season.number, absent.size, aired.size, if (whole) "" else absent.joinToString(",")),
                )
            }
        }
    }

    private companion object {
        const val CACHE_MS = 12L * 60 * 60 * 1000
    }
}
