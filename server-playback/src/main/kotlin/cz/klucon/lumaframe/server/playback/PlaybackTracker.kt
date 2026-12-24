/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** One playback in progress (by sign-in session). */
data class NowPlaying(
    val user: String,
    val profile: String?,
    val device: String?,
    val itemId: Long,
    val positionMs: Long,
    val durationMs: Long?,
    /** direct | remux | transcode */
    val method: String,
    val hardware: Boolean,
    val updatedAt: Instant,
)

/**
 * What is playing right now (Dashboard): in memory by sign-in session, filled by position reports
 * and by starting a transcode. An entry without a report for longer than [timeout] is considered finished.
 */
class PlaybackTracker(
    private val clock: Clock = Clock.systemUTC(),
    private val timeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS),
) {
    private val entries = ConcurrentHashMap<String, NowPlaying>()

    /** A position report from the player; the playback method stays from the transcode, otherwise "direct". */
    fun progress(
        session: String,
        user: String,
        profile: String?,
        device: String?,
        itemId: Long,
        positionMs: Long,
        durationMs: Long?,
    ) {
        entries.compute(session) { _, old ->
            val same = old != null && (old.itemId == itemId || old.itemId == UNKNOWN_ITEM)
            NowPlaying(
                user,
                profile,
                device,
                itemId,
                positionMs,
                durationMs,
                if (same) old.method else "direct",
                same && old.hardware,
                clock.instant(),
            )
        }
    }

    /** A transcode / remux started (the item is filled in from the first position report). */
    fun stream(
        session: String,
        user: String,
        profile: String?,
        device: String?,
        method: String,
        hardware: Boolean,
    ) {
        entries[session] = NowPlaying(user, profile, device, UNKNOWN_ITEM, 0, null, method, hardware, clock.instant())
    }

    fun stopped(session: String) {
        entries.remove(session)
    }

    /** Current playbacks (newest first); expired entries are discarded. */
    fun current(): List<NowPlaying> {
        val limit = clock.instant().minus(timeout)
        entries.entries.removeIf { it.value.updatedAt.isBefore(limit) }
        return entries.values.filter { it.itemId != UNKNOWN_ITEM }.sortedByDescending { it.updatedAt }
    }

    private companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 90L
        const val UNKNOWN_ITEM = -1L
    }
}
