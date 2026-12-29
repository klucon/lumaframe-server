/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.playback.PlaybackTracker
import cz.klucon.lumaframe.server.storage.PlaybackHistoryStore
import cz.klucon.lumaframe.server.storage.PlaybackStats
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * The playback record: the live overview ([tracker]) and the history in the database. A watch = sign-in session +
 * item; after a pause longer than [gap] or another item a new one starts. Start, buffering and errors go to the log.
 */
class PlaybackLog(
    val tracker: PlaybackTracker,
    private val history: PlaybackHistoryStore?,
    private val clock: Clock = Clock.systemUTC(),
    private val gap: Duration = Duration.ofMinutes(GAP_MINUTES),
) {
    private val log = LoggerFactory.getLogger(PlaybackLog::class.java)

    private data class Open(
        val id: Long,
        val itemId: Long,
        val positionMs: Long,
        val at: Instant,
        val stalls: Int,
        val error: String?,
    )

    private val open = ConcurrentHashMap<String, Open>()

    /** Playback events for webhooks; null = none. */
    @Volatile var events: PlaybackEvents? = null

    fun progress(
        sessionKey: String,
        session: AuthenticatedSession,
        itemId: Long,
        body: ProgressRequest,
    ) {
        val name = session.user.displayName.ifBlank { session.user.username }
        tracker.progress(sessionKey, name, session.profileName, session.device, itemId, body.positionMs, body.durationMs)
        events?.let { e ->
            runCatching {
                e.report(
                    PlaybackReport(
                        sessionKey,
                        name,
                        session.profileName,
                        session.device,
                        itemId,
                        body.positionMs,
                        body.durationMs,
                        body.state,
                    ),
                )
            }
        }
        val store = history ?: return
        // Concurrent reports of the same session do not create two history rows.
        runCatching { synchronized(open) { record(store, sessionKey, session, name, itemId, body) } }
            .onFailure { log.warn("Could not write playback history: {}", it.message) }
    }

    fun recent(limit: Int) = history?.recent(limit).orEmpty()

    private fun record(
        store: PlaybackHistoryStore,
        sessionKey: String,
        session: AuthenticatedSession,
        name: String,
        itemId: Long,
        body: ProgressRequest,
    ) {
        val now = clock.instant()
        val current = tracker.current().firstOrNull { it.itemId == itemId && it.user == name && it.device == session.device }
        val method = current?.method ?: "direct"
        val hardware = current?.hardware == true
        val stats = body.stats?.let { PlaybackStats(it.startupMs, it.stalls, it.stallMs, it.droppedFrames, it.bandwidthKbps, it.error) }
        val previous = open[sessionKey]?.takeIf { it.itemId == itemId && Duration.between(it.at, now) < gap }
        val id = previous?.id ?: start(store, session, name, itemId, body.positionMs, method, hardware)
        store.update(id, body.positionMs, body.durationMs, watchedDelta(previous, body.positionMs, now), method, hardware, stats)
        if (stats != null) logQuality(name, session.ip, stats, previous)
        open[sessionKey] = Open(id, itemId, body.positionMs, now, stats?.stalls ?: 0, stats?.error)
        // Sessions silent for a long time are forgotten – the map does not grow forever.
        open.entries.removeIf { Duration.between(it.value.at, now) > STALE }
    }

    private fun start(
        store: PlaybackHistoryStore,
        session: AuthenticatedSession,
        name: String,
        itemId: Long,
        positionMs: Long,
        method: String,
        hardware: Boolean,
    ): Long {
        log.info("Playback: {} ({}, {}) – item {}, {}", name, session.device ?: "?", session.ip ?: "?", itemId, method)
        return store.start(session.user.id, session.profileId, itemId, session.device, session.ip, positionMs, method, hardware)
    }

    /** Watched = the position advance, at most by the elapsed time (+5 s margin); fast-forwarding does not count. */
    private fun watchedDelta(
        previous: Open?,
        positionMs: Long,
        now: Instant,
    ): Long {
        if (previous == null) return 0
        val elapsed = Duration.between(previous.at, now).toMillis()
        return (positionMs - previous.positionMs).coerceIn(0, elapsed + SLACK_MS)
    }

    private fun logQuality(
        name: String,
        ip: String?,
        stats: PlaybackStats,
        previous: Open?,
    ) {
        if (stats.stalls > (previous?.stalls ?: 0)) {
            log.warn(
                "Playback {} ({}): buffering {}× for {} ms in total, connection {} kb/s",
                name,
                ip ?: "?",
                stats.stalls,
                stats.stallMs,
                stats.bandwidthKbps ?: "?",
            )
        }
        if (stats.error != null && stats.error != previous?.error) log.warn("Playback {} ({}): error {}", name, ip ?: "?", stats.error)
    }

    private companion object {
        val STALE: Duration = Duration.ofHours(6)
        const val GAP_MINUTES = 10L
        const val SLACK_MS = 5_000L
    }
}
