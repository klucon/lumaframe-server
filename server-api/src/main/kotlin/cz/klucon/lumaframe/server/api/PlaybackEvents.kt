/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.EventItem
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** One position report for playback events: who, what and the player state (playing | paused | stopped; null = playing). */
data class PlaybackReport(
    val session: String,
    val user: String,
    val profile: String?,
    val device: String?,
    val itemId: Long,
    val positionMs: Long,
    val durationMs: Long?,
    val state: String?,
)

/**
 * Playback events for webhooks from the players' position reports: started, paused, resumed and stopped (finished
 * = played to the end). A player that stops reporting is considered stopped after [playTimeout] (playing) or
 * [pauseTimeout] (paused); [sweep] checks that.
 */
class PlaybackEvents(
    private val emit: (String, JsonObject) -> Unit,
    private val item: (Long) -> EventItem?,
    private val clock: Clock = Clock.systemUTC(),
    private val playTimeout: Duration = Duration.ofSeconds(PLAY_TIMEOUT_SECONDS),
    private val pauseTimeout: Duration = Duration.ofMinutes(PAUSE_TIMEOUT_MINUTES),
) {
    private data class State(
        val report: PlaybackReport,
        val paused: Boolean,
        val ended: Boolean,
        val at: Instant,
    )

    private val states = ConcurrentHashMap<String, State>()

    fun report(r: PlaybackReport) =
        synchronized(states) {
            var old = states[r.session]
            if (old != null && old.report.itemId != r.itemId) {
                if (!old.ended) send(WebhookEvents.PLAYBACK_STOPPED, old.report, finished = false)
                old = null
            }
            val finished = r.durationMs?.let { it > 0 && r.positionMs >= it * FINISHED_PERCENT / PERCENT } == true
            when {
                // Late reports after the end of the same title.
                old?.ended == true -> if (!finished) start(r) else states[r.session] = old.copy(at = clock.instant())
                r.state == STOPPED -> stop(r, finished, old != null)
                finished -> {
                    if (old == null) send(WebhookEvents.PLAYBACK_STARTED, r)
                    send(WebhookEvents.PLAYBACK_STOPPED, r, finished = true)
                    states[r.session] = State(r, paused = false, ended = true, at = clock.instant())
                }
                old == null -> start(r)
                else -> change(old, r)
            }
        }

    /** Players that stopped reporting are stopped; finished ones are forgotten. */
    fun sweep() =
        synchronized(states) {
            val now = clock.instant()
            states.entries.removeIf { (_, s) ->
                val limit = if (s.paused) pauseTimeout else playTimeout
                val silent = Duration.between(s.at, now) > limit
                if (silent && !s.ended) send(WebhookEvents.PLAYBACK_STOPPED, s.report, finished = false)
                silent
            }
        }

    private fun start(r: PlaybackReport) {
        send(WebhookEvents.PLAYBACK_STARTED, r)
        if (r.state == PAUSED) send(WebhookEvents.PLAYBACK_PAUSED, r)
        states[r.session] = State(r, r.state == PAUSED, ended = false, at = clock.instant())
    }

    private fun stop(
        r: PlaybackReport,
        finished: Boolean,
        known: Boolean,
    ) {
        if (known) send(WebhookEvents.PLAYBACK_STOPPED, r, finished)
        states.remove(r.session)
    }

    private fun change(
        old: State,
        r: PlaybackReport,
    ) {
        val paused = r.state == PAUSED
        if (paused != old.paused) send(if (paused) WebhookEvents.PLAYBACK_PAUSED else WebhookEvents.PLAYBACK_RESUMED, r)
        states[r.session] = State(r, paused, ended = false, at = clock.instant())
    }

    private fun send(
        event: String,
        r: PlaybackReport,
        finished: Boolean? = null,
    ) {
        val title = runCatching { item(r.itemId) }.getOrNull()
        emit(
            event,
            buildJsonObject {
                put("user", r.user)
                put("profile", r.profile)
                put("device", r.device)
                put("item", title?.toJson() ?: buildJsonObject { put("id", r.itemId) })
                put("positionMs", r.positionMs)
                put("durationMs", r.durationMs)
                if (finished != null) put("finished", finished)
            },
        )
    }

    private companion object {
        const val PAUSED = "paused"
        const val STOPPED = "stopped"
        const val PLAY_TIMEOUT_SECONDS = 60L
        const val PAUSE_TIMEOUT_MINUTES = 30L
        const val FINISHED_PERCENT = 95
        const val PERCENT = 100
    }
}

/** A title in event data. */
internal fun EventItem.toJson(): JsonObject =
    buildJsonObject {
        put("id", id)
        put("kind", kind)
        put("title", title)
        put("year", year)
        put("libraryId", libraryId)
        if (seriesTitle != null) put("seriesTitle", seriesTitle)
        if (season != null) put("season", season)
        if (episode != null) put("episode", episode)
    }
