/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.storage.LiveProgramme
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

    /**
     * #443: a watched programme is marked watched in the library. Set by the routes (profiles and the library are there);
     * without it only the watching time is recorded.
     */
    @Volatile
    var programmes: LiveProgrammeWatch? = null

    private data class Watch(
        val userId: Long,
        val profileId: Long?,
        val stationId: Long,
        val name: String,
        val at: Instant,
        val pendingMs: Long = 0,
        val rowId: Long? = null,
        val session: AuthenticatedSession? = null,
        val epgIds: List<String> = emptyList(),
        /** The programme on air while watching and the time watched within it. */
        val programme: LiveProgramme? = null,
        val programmeMs: Long = 0,
        val programmeDone: Boolean = false,
    )

    private val watching = ConcurrentHashMap<String, Watch>()

    /** The viewer [owner] started watching a channel. */
    fun started(
        owner: String,
        session: AuthenticatedSession,
        stationId: Long,
        name: String,
        epgIds: List<String> = emptyList(),
    ) {
        if (owner.isEmpty()) return
        purgeIdle()
        watching.remove(owner)?.let(::flush)
        watching[owner] = Watch(session.user.id, session.profileId, stationId, name, clock.instant(), session = session, epgIds = epgIds)
    }

    /** The player asked for more segments. */
    fun heartbeat(owner: String) {
        val now = clock.instant()
        // Writing inside compute: concurrent heartbeats do not create two rows and do not overwrite a finished watch.
        watching.computeIfPresent(owner) { _, w ->
            val step = Duration.between(w.at, now)
            val add = if (step.isNegative || step > maxStep) 0 else step.toMillis()
            val updated = programme(w.copy(at = now, pendingMs = w.pendingMs + add), now, add)
            if (updated.pendingMs >= flushAfter.toMillis()) flush(updated) else updated
        }
    }

    /**
     * Adds [add] ms to the programme on air at [now]; a new programme starts counting from zero. Once the viewer has seen
     * [WATCHED] of its length, it is reported once to [programmes].
     */
    private fun programme(
        w: Watch,
        now: Instant,
        add: Long,
    ): Watch {
        val tracker = programmes
        val session = w.session
        val counting = w.epgIds.isNotEmpty() && add > 0
        if (tracker == null || session == null || !counting) return w
        val current = w.programme?.takeIf { !now.isBefore(it.start) && now.isBefore(it.stop) }
        val watch =
            if (current != null) {
                w.copy(programmeMs = w.programmeMs + add)
            } else {
                val next = runCatching { tracker.onAir(w.epgIds, now) }.getOrNull()
                w.copy(programme = next, programmeMs = if (next == null) 0 else add, programmeDone = false)
            }
        val length = watch.programme?.let { Duration.between(it.start, it.stop).toMillis() } ?: 0
        val reached = !watch.programmeDone && length > 0 && watch.programmeMs >= length * WATCHED
        if (reached) {
            runCatching { tracker.watched(session, watch.programme!!) }
                .onFailure { log.warn("Could not mark a watched programme: {}", it.message) }
        }
        return if (reached) watch.copy(programmeDone = true) else watch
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

        /** Share of a programme's length that counts as watched (same idea as a finished film). */
        const val WATCHED = 0.8
    }
}

/** Guide lookup and the action for a watched programme; kept apart so [LiveWatchLog] stays testable. */
interface LiveProgrammeWatch {
    /** The programme on air at [at] on a channel with the guide ids [epgIds], or null. */
    fun onAir(
        epgIds: List<String>,
        at: Instant,
    ): LiveProgramme?

    /** The viewer has seen most of [programme]. */
    fun watched(
        session: AuthenticatedSession,
        programme: LiveProgramme,
    )
}
