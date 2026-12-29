/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Programme reminders and programme details in the guide. */
class LiveReminderStoreTest {
    private lateinit var db: Database

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun id(sql: String): Long =
        db.dataSource.connection.use { c -> c.createStatement().executeQuery(sql).use { rs -> rs.next().let { rs.getLong(1) } } }

    @Test
    fun userAndProfileReminders() {
        val user = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('a', 'A', 'x', 'user') RETURNING id")
        val station = id("INSERT INTO live_station (origin_addon, name) VALUES ('m3u', 'ČT1') RETURNING id")
        val store = LiveReminderStore(db.dataSource)
        val now = Instant.parse("2026-11-29T10:00:00Z")
        val soon = LiveReminder(station, now.plus(Duration.ofHours(1)), now.plus(Duration.ofHours(2)), "Film")
        val over = LiveReminder(station, now.minus(Duration.ofHours(3)), now.minus(Duration.ofHours(2)), "Skončil")
        assertTrue(store.add(user, null, soon))
        assertTrue(store.add(user, null, soon), "nothing changes the second time")
        assertTrue(store.add(user, null, over))
        assertFalse(store.add(user, null, soon.copy(stationId = station + 99)), "non-existent channel")
        assertEquals(listOf(soon), store.list(user, null, now), "a finished programme is deleted")
        assertEquals(emptyList(), store.list(user, 12345, now), "another profile")
        store.remove(user, null, station, soon.start)
        assertEquals(emptyList(), store.list(user, null, now))
    }

    @Test
    fun myEveningSwitchesByItself() {
        val user = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('a', 'A', 'x', 'user') RETURNING id")
        val station = id("INSERT INTO live_station (origin_addon, name) VALUES ('m3u', 'ČT1') RETURNING id")
        val store = LiveReminderStore(db.dataSource)
        val now = Instant.parse("2026-11-29T10:00:00Z")
        val film = LiveReminder(station, now.plus(Duration.ofHours(1)), now.plus(Duration.ofHours(2)), "Film")
        assertTrue(store.add(user, null, film))
        assertTrue(store.add(user, null, film.copy(autoSwitch = true)), "an existing reminder joins the evening")
        assertEquals(listOf(film.copy(autoSwitch = true)), store.list(user, null, now))
        assertTrue(store.add(user, null, film))
        assertEquals(listOf(film), store.list(user, null, now), "and leaves it again")
    }

    @Test
    fun programmeDetailsInGuide() {
        val store = LiveGuideStore(db.dataSource)
        val start = Instant.parse("2026-11-29T10:00:00Z")
        val p = LiveProgramme("A", start, start.plus(Duration.ofHours(1)), "Seriál", null, "Pilot", "drama", "S2E5", 2019)
        store.replace(listOf("A"), listOf(p), start.minus(Duration.ofDays(1)))
        assertEquals(listOf(p), store.programmes(listOf("A"), start, start.plus(Duration.ofHours(2))))
    }
}
