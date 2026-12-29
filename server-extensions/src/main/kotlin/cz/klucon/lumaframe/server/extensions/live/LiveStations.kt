/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import cz.klucon.lumaframe.server.storage.LiveChannel
import cz.klucon.lumaframe.server.storage.LiveGroup
import cz.klucon.lumaframe.server.storage.LiveGroupStore
import cz.klucon.lumaframe.server.storage.LiveStation
import cz.klucon.lumaframe.server.storage.LiveStationStore
import cz.klucon.lumaframe.server.storage.StationSource

/** A channel with its sources in playback order. */
data class StationView(
    val station: LiveStation,
    val sources: List<LiveChannel>,
    /** The administrator's custom categories in their order. */
    val groups: List<LiveGroup> = emptyList(),
) {
    val id: Long get() = station.id
    val main: LiveChannel get() = sources.first()

    /** The logo of the source selected by the administrator, otherwise of the first source that has a logo. */
    val logo: String? get() = sources.firstOrNull { it.id == station.logoChannel }?.logo ?: sources.firstNotNullOfOrNull { it.logo }

    /** Audio languages of the sources in playback order; sources without a set language are not listed. */
    val languages: List<String> get() = sources.mapNotNull { it.audioLanguage }.distinct()

    /**
     * Sources in order for playback in [language] (unknown or null = the language of the first source): first sources in that
     * language, then without a language, and the others last – a source outage changes the language only when nothing else is left.
     */
    fun playback(language: String?): StationView {
        val wanted = language?.takeIf { it in languages } ?: main.audioLanguage ?: return this
        return copy(
            sources =
                sources.sortedBy {
                    when (it.audioLanguage) {
                        wanted -> 0
                        null -> 1
                        else -> 2
                    }
                },
        )
    }

    /** The channel guide: a manually selected guide channel, no guide, or the EPG ID of the sources from the playlist (exact match). */
    val epgIds: List<String> get() =
        when (station.guideMode) {
            "manual" -> listOfNotNull(station.guideId)
            "none" -> emptyList()
            else -> sources.mapNotNull { it.epgId }.distinct()
        }

    /** The check found that no source streams – only a marker in the admin, the channel is not hidden from viewers. */
    val offAir: Boolean get() = sources.all { s -> s.check.let { it != null && it.status != "ok" } }
}

/**
 * Live TV channels: assigning sources by key (automatically within an add-on), source order and proposals
 * to merge channels of different add-ons with the same key.
 */
class LiveStations(
    private val live: LiveTvService,
    val store: LiveStationStore,
) {
    /** Custom categories. */
    val groups = LiveGroupStore(store.dataSource)

    /** Assigns the add-on's sources to channels (after loading channels and on the first start). */
    fun assign(addonId: String): Int {
        val sources =
            live.store.channels(listOf(addonId), all = true).map {
                StationSource(
                    it.id,
                    it.stationId,
                    it.pinned,
                    StationKeys.key(it.name, it.epgId),
                    it.name,
                    it.customName,
                    it.customNumber,
                    it.hidden,
                )
            }
        return store.assign(addonId, sources, StationKeys::displayName)
    }

    /**
     * Channels for viewers: not hidden, with at least one usable source (enabled category, not disabled, available).
     * With custom categories enabled only filed ones; otherwise custom categories are not shown to viewers.
     * The custom categories belong to live TV: stations of [ungrouped] add-ons (radio) ignore them and keep their own categories.
     */
    fun visible(
        addons: Collection<String>,
        ungrouped: Collection<String> = emptySet(),
    ): List<StationView> =
        views(live.store.channels(addons, all = false))
            .filter { !it.station.hidden }
            .mapNotNull { view ->
                when {
                    !groups.active || view.station.originAddon in ungrouped -> view.copy(groups = emptyList())
                    view.groups.isNotEmpty() -> view
                    else -> null
                }
            }

    /**
     * Channels with all sources including hidden ones (admin). What enabled provider sources no longer have is not shown;
     * edits and filing stay stored and apply again when the channel returns.
     */
    fun all(addons: Collection<String>): List<StationView> = views(live.store.channels(addons, all = true).filter { !it.missing })

    /** Overview of a provider swap [from] → [to]; the old provider may be disabled. */
    fun swap(
        from: String,
        to: String,
    ): LiveSwap = LiveSwapper.plan(from, to, store.stations().associateBy { it.id }, live.store.channels(listOf(from, to), all = true))

    fun visibleStation(
        id: Long,
        addons: Collection<String>,
        ungrouped: Collection<String> = emptySet(),
    ): StationView? = visible(addons, ungrouped).firstOrNull { it.id == id }

    /**
     * Merge proposals: channels of different add-ons with the same key that the administrator has not rejected and whose guides
     * (`epg_id`) do not contradict each other.
     */
    fun proposals(addons: Collection<String>): List<List<StationView>> =
        all(addons)
            .filter { it.station.mergeKey != null && !it.station.mergeDismissed }
            .groupBy { it.station.mergeKey }
            .values
            .filter { group -> group.map { it.station.originAddon }.distinct().size > 1 && compatible(group) }
            // The merge target is the first channel: the one with the most sources (otherwise the one created earlier).
            .map { group -> group.sortedWith(compareBy({ -it.sources.size }, { it.id })) }

    private fun compatible(group: List<StationView>): Boolean {
        val keys = group.map { s -> s.sources.mapNotNull { StationKeys.epgKey(it.epgId) }.toSet() }.filter { it.isNotEmpty() }
        // Different audio languages: only the administrator may merge them, not a bulk proposal.
        val languages = group.map { it.languages.toSet() }.filter { it.isNotEmpty() }
        return listOf(keys, languages).all { sets -> sets.size < 2 || sets.reduce { a, b -> a intersect b }.isNotEmpty() }
    }

    private fun views(channels: List<LiveChannel>): List<StationView> {
        val stations = store.stations().associateBy { it.id }
        val membership = groups.membership()
        // Channel order (the same for the web and the apps): numbered by number, below them unnumbered alphabetically A→Z.
        return channels
            .filter { it.stationId != null }
            .groupBy { it.stationId!! }
            .mapNotNull { (id, sources) -> stations[id]?.let { StationView(it, ordered(it, sources), membership[id].orEmpty()) } }
            .sortedWith(compareBy(STATION_ORDER) { it.station })
    }

    /**
     * Manual order, then working sources (check: streaming / unchecked → stalling → not streaming), sources of the add-on
     * the channel came from, and quality (measured, otherwise by name: 1080p → … → H.265).
     */
    private fun ordered(
        station: LiveStation,
        sources: List<LiveChannel>,
    ): List<LiveChannel> =
        sources.sortedWith(
            compareBy<LiveChannel>(
                { it.priority ?: Int.MAX_VALUE },
                { STATUS_RANK[it.check?.status] ?: 0 },
                { if (it.addonId == station.originAddon) 0 else 1 },
                { quality(it) },
                { it.id },
            ),
        )
}

private val STATUS_RANK = mapOf("ok" to 0, "stall" to 1, "dead" to 2)

/** Source quality: the measured codec and picture height, otherwise an estimate from the name ([StationKeys.rank]). */
private fun quality(source: LiveChannel): Int {
    val check = source.check
    return when {
        check?.codec == null -> StationKeys.rank(source.name)
        check.codec == "hevc" -> StationKeys.rank("H265")
        (check.height ?: 0) >= FULL_HD -> StationKeys.rank("1080p")
        else -> StationKeys.rank("")
    }
}

private const val FULL_HD = 1080

/** Channel sorting: with an assigned number by number, then unnumbered alphabetically (locale collation, case-insensitive). */
internal val STATION_ORDER: Comparator<LiveStation> =
    run {
        val collator =
            java.text.Collator
                .getInstance(java.util.Locale.forLanguageTag("cs"))
                .apply { strength = java.text.Collator.SECONDARY }
        compareBy<LiveStation> { it.customNumber == null }
            .thenBy { it.customNumber ?: 0 }
            .thenComparator { a, b -> collator.compare(a.title, b.title) }
    }
