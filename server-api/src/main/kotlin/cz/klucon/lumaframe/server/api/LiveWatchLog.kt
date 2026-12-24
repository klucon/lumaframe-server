/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.storage.WatchStatsStore
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Live TV watching time for statistics. The player refreshes the segment playlist (HLS) or the manifest (DASH) every
 * few seconds; each refresh adds the time since the previous one (at most [maxStep], a longer gap = an interruption). It is
 * written to the database after collecting [flushAfter], so it is not written on every refresh.
 */
class LiveWatchLog(
    private val store: WatchStatsStore?,
    private val clock: Clock = Clock.systemUTC(),
    private val maxStep: Duration = Duration.ofSeconds(MAX_STEP_S),
    private val flushAfter: Duration = Duration.ofSeconds(FLUSH_S),
) {
    private val log = LoggerFactory.getLogger(LiveWatchLog::class.java)

    private data class Watch(
        val userId: Long,
        val profileId: Long?,
        val stationId: Long,
        val name: String,
        val at: Instant,
        val pendingMs: Long = 0,
        val rowId: Long? = null,
    )

    private val watching = ConcurrentHashMap<String, Watch>()

    /** The viewer [owner] started watching a channel. */
    fun started(
        owner: String,
        session: AuthenticatedSession,
        stationId: Long,
        name: String,
    ) {
        if (owner.isEmpty()) return
        purgeIdle()
        watching.remove(owner)?.let(::flush)
        watching[owner] = Watch(session.user.id, session.profileId, stationId, name, clock.instant())
    }

    /** The player asked for more segments. */
    fun heartbeat(owner: String) {
        val now = clock.instant()
        // Writing inside compute: concurrent heartbeats do not create two rows and do not overwrite a finished watch.
        watching.computeIfPresent(owner) { _, w ->
            val step = Duration.between(w.at, now)
            val add = if (step.isNegative || step > maxStep) 0 else step.toMillis()
            val updated = w.copy(at = now, pendingMs = w.pendingMs + add)
            if (updated.pendingMs >= flushAfter.toMillis()) flush(updated) else updated
        }
    }

    /** A player silent for longer than [IDLE_S] (closed without ending) is written and forgotten. */
    private fun purgeIdle() {
        val limit = clock.instant().minusSeconds(IDLE_S)
        watching.entries.filter { it.value.at.isBefore(limit) }.forEach { (owner, w) -> if (watching.remove(owner, w)) flush(w) }
    }

    /** The end of watching (player closed). */
    fun stopped(owner: String) {
        watching.remove(owner)?.let(::flush)
    }

    private fun flush(w: Watch): Watch {
        val s = store
        if (s == null || w.pendingMs <= 0) return w.copy(pendingMs = 0)
        return runCatching {
            val id = w.rowId
            if (id == null) {
                w.copy(rowId = s.liveStart(w.userId, w.profileId, w.stationId, w.name, w.pendingMs).takeIf { it > 0 }, pendingMs = 0)
            } else {
                s.liveAdd(id, w.pendingMs)
                w.copy(pendingMs = 0)
            }
        }.getOrElse {
            log.warn("Could not record live TV viewing: {}", it.message)
            w
        }
    }

    private companion object {
        const val MAX_STEP_S = 60L
        const val FLUSH_S = 30L
        const val IDLE_S = 600L
    }
}
