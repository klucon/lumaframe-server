/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.domain.User
import cz.klucon.lumaframe.server.storage.LiveProgramme
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** #443: a programme watched on live TV is reported once after most of it was seen. */
class LiveProgrammeWatchTest {
    private val start = Instant.parse("2026-12-27T19:00:00Z")
    private val film = LiveProgramme("ch1", start, start.plus(Duration.ofMinutes(100)), "Film", null, year = 2001)
    private val session = AuthenticatedSession(User(1, "u1", "Uživatel", Role.USER, false), "csrf")

    private class MovingClock(
        var now: Instant,
    ) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?) = this

        override fun instant() = now
    }

    private fun watch(minutes: Long): List<LiveProgramme> {
        val clock = MovingClock(start)
        val seen = mutableListOf<LiveProgramme>()
        val log = LiveWatchLog(null, clock)
        log.programmes =
            object : LiveProgrammeWatch {
                override fun onAir(
                    epgIds: List<String>,
                    at: Instant,
                ) = film.takeIf { !at.isBefore(it.start) && at.isBefore(it.stop) }

                override fun watched(
                    session: AuthenticatedSession,
                    programme: LiveProgramme,
                ) {
                    seen += programme
                }
            }
        log.started("owner", session, 1, "Stanice", listOf("ch1"))
        repeat((minutes * 2).toInt()) {
            clock.now = clock.now.plusSeconds(30)
            log.heartbeat("owner")
        }
        return seen
    }

    @Test
    fun mostOfTheProgrammeCountsOnce() {
        assertEquals(listOf(film), watch(100))
    }

    @Test
    fun aShortLookDoesNotCount() {
        assertEquals(emptyList(), watch(70))
    }

    @Test
    fun episodeNumbersOnlyFromTheUsualForm() {
        assertEquals(2 to 5, episodeNumbers("S2E5"))
        assertEquals(1 to 12, episodeNumbers("s01 e12"))
        assertNull(episodeNumbers("Díl 5"))
        assertNull(episodeNumbers(null))
    }
}
