/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.extensions.live.StationView
import cz.klucon.lumaframe.server.storage.LiveProgramme
import cz.klucon.lumaframe.server.storage.RecordedProgramme
import cz.klucon.lumaframe.server.storage.Recording
import cz.klucon.lumaframe.server.storage.RecordingRule
import cz.klucon.lumaframe.server.storage.RecordingStatus
import java.time.Duration
import java.time.Instant

/** Planning recordings by the guide: shifted programmes and new episodes of series recordings. */
class RecordingPlanner(
    private val live: LiveTvContext,
) {
    private val store = live.recorder.store

    /** Schedules a programme at the user's request, with [repeat] also all further ones with the same title. */
    fun record(
        userId: Long,
        station: StationView,
        p: LiveProgramme,
        repeat: Boolean,
    ) {
        if (repeat && store.rule(station.id, p.title) == null) store.saveRule(userId, station.id, p.title, null)
        store.schedule(userId, store.rule(station.id, p.title)?.id, station.id to station.station.title, p.recorded(), manual = true)
        if (repeat) plan()
    }

    /** Walks the guide ahead; returns the number of newly scheduled recordings. */
    @Synchronized
    fun plan(now: Instant = Instant.now()): Int {
        val rules = store.rules()
        val waiting = store.open().filter { it.status == RecordingStatus.SCHEDULED }
        val wanted = (rules.map { it.stationId } + waiting.mapNotNull { it.stationId }).toSet()
        if (wanted.isEmpty()) return 0
        val stations = live.stations.visible(live.service.addons().map { it.id }).filter { it.id in wanted }
        val guide = programmes(live, stations, now, now.plus(AHEAD))
        val byStation = stations.associate { it.id to (it to it.programmes(guide)) }
        waiting.forEach { r -> byStation[r.stationId]?.let { (_, list) -> follow(r, list) } }
        return rules.sumOf { rule -> byStation[rule.stationId]?.let { (station, list) -> apply(rule, station, list, now) } ?: 0 }
    }

    /** The programme shifted in the guide: the recording follows the nearest one with the same title; if it vanished, the time stays. */
    private fun follow(
        r: Recording,
        programmes: List<LiveProgramme>,
    ) {
        val moved = movedProgramme(r, programmes) ?: return
        val taken = moved.start != r.start && store.find(r.stationId!!, moved.start) != null
        if (!taken && (moved.start != r.start || moved.stop != r.stop)) store.move(r.id, moved.start, moved.stop)
    }

    private fun apply(
        rule: RecordingRule,
        station: StationView,
        programmes: List<LiveProgramme>,
        now: Instant,
    ): Int {
        if (live.recorder.sources(station).isEmpty()) return 0
        val known = store.all().filter { it.ruleId == rule.id && it.status != RecordingStatus.FAILED }.mapNotNull { it.programme.episode }
        val episodes = known.toMutableSet()
        return programmes.filter { it.title == rule.title && it.start > now }.count { p ->
            // A rerun of an episode already recorded or scheduled is skipped (only when the guide numbers episodes).
            val repeat = p.episode != null && p.episode in episodes
            val planned = !repeat && store.schedule(rule.userId, rule.id, station.id to station.station.title, p.recorded()) != null
            if (planned) p.episode?.let(episodes::add)
            planned
        }
    }

    private companion object {
        val AHEAD: Duration = Duration.ofDays(14)
    }
}

/** The guide programme the recording belongs to: the same start and title, otherwise the nearest same title within three hours. */
internal fun movedProgramme(
    r: Recording,
    programmes: List<LiveProgramme>,
): LiveProgramme? {
    val same = programmes.filter { it.title == r.programme.title }
    return same.firstOrNull { it.start == r.start }
        ?: same.minByOrNull { Duration.between(r.start, it.start).abs() }?.takeIf { Duration.between(r.start, it.start).abs() <= MAX_SHIFT }
}

internal fun LiveProgramme.recorded() = RecordedProgramme(title, start, stop, subtitle, episode, description, category)

/** Recordings that do not fit side by side because of the provider's connection count; [provider] and [limit] by the first source. */
internal fun conflicts(
    recordings: List<Recording>,
    options: RecordingOptions,
    provider: (Recording) -> String?,
    limit: (String) -> Int?,
): Set<Long> {
    val open = recordings.filter { it.status.open }
    return open
        .filter { r ->
            val addon = provider(r)
            val max = addon?.let(limit)
            val parallel =
                open.filter { provider(it) == addon && options.begin(it) < options.end(r) && options.end(it) > options.begin(r) }
            max != null && parallel.map { it.stationId }.distinct().size > max
        }.map { it.id }
        .toSet()
}

private val MAX_SHIFT = Duration.ofHours(3)
