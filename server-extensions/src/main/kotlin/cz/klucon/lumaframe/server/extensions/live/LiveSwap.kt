/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import cz.klucon.lumaframe.server.storage.LiveChannel
import cz.klucon.lumaframe.server.storage.LiveStation

/** A channel in the provider swap overview: its sources only from one of the two providers. */
data class SwapStation(
    val station: LiveStation,
    val sources: List<LiveChannel>,
)

/** A pair: a channel of the old provider and one of the new that match exactly ([by] = `epg` or `name`). */
data class SwapPair(
    val old: SwapStation,
    val new: SwapStation,
    val by: String,
)

/** Overview of a provider swap [from] → [to]. */
data class LiveSwap(
    val pairs: List<SwapPair>,
    /** Channels of the old provider without an unambiguous match. */
    val unmatched: List<SwapStation>,
    /** Channels of the new provider that nothing matched. */
    val unused: List<SwapStation>,
    /** Channels that already have sources from both providers (the swap happened for them). */
    val done: Int,
)

/**
 * Provider swap: the administrator's edits belong to the channel, so a channel of the old provider only needs the new provider's
 * source added. Only an exact match pairs – the same guide ID (`epg_id`) or the same name (case-insensitive);
 * ambiguous matches (several candidates) stay for manual assignment.
 */
object LiveSwapper {
    fun plan(
        from: String,
        to: String,
        stations: Map<Long, LiveStation>,
        channels: List<LiveChannel>,
    ): LiveSwap {
        val byStation = channels.filter { it.stationId != null }.groupBy { it.stationId!! }
        val old = mutableListOf<SwapStation>()
        val new = mutableListOf<SwapStation>()
        var done = 0
        byStation.forEach { (id, sources) ->
            val station = stations[id] ?: return@forEach
            val fromOld = sources.any { it.addonId == from }
            val fromNew = sources.filter { it.addonId == to && !it.missing }
            when {
                fromOld && fromNew.isNotEmpty() -> done++
                fromOld -> old += SwapStation(station, sources.filter { it.addonId == from })
                fromNew.isNotEmpty() && sources.all { it.addonId == to } -> new += SwapStation(station, fromNew)
            }
        }
        val pairs = mutableListOf<SwapPair>()
        val used = mutableSetOf<Long>()
        for (rule in listOf("epg" to ::epgKeys, "name" to ::nameKeys)) {
            val index =
                new
                    .filter { it.station.id !in used }
                    .flatMap { s ->
                        rule.second(s).map { it to s }
                    }.groupBy({ it.first }, { it.second })
            old.filter { o -> pairs.none { it.old === o } }.forEach { o ->
                val candidates =
                    rule
                        .second(
                            o,
                        ).flatMap { index[it].orEmpty() }
                        .distinctBy { it.station.id }
                        .filter { it.station.id !in used }
                if (candidates.size == 1 && claimedOnce(candidates.single(), rule.second, old, pairs)) {
                    pairs += SwapPair(o, candidates.single(), rule.first)
                    used += candidates.single().station.id
                }
            }
        }
        return LiveSwap(
            pairs.sortedWith(compareBy(STATION_ORDER) { it.old.station }),
            old.filter { o -> pairs.none { it.old === o } }.sortedWith(compareBy(STATION_ORDER) { it.station }),
            new.filter { it.station.id !in used }.sortedWith(compareBy(STATION_ORDER) { it.station }),
            done,
        )
    }

    /** A new channel pairs only when exactly one old channel wants it (otherwise ambiguous). */
    private fun claimedOnce(
        candidate: SwapStation,
        keys: (SwapStation) -> Set<String>,
        old: List<SwapStation>,
        pairs: List<SwapPair>,
    ): Boolean {
        val wanted = keys(candidate)
        return old.count { o -> pairs.none { it.old === o } && keys(o).any { it in wanted } } == 1
    }

    private fun epgKeys(s: SwapStation): Set<String> =
        s.sources
            .mapNotNull { it.epgId?.trim()?.lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun nameKeys(s: SwapStation): Set<String> =
        (listOfNotNull(s.station.name, s.station.customName) + s.sources.map { it.name })
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
}
