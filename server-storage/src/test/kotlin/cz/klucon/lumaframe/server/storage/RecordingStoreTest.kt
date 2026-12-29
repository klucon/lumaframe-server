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
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Recordings and series recording rules. */
class RecordingStoreTest {
    private lateinit var db: Database
    private lateinit var store: RecordingStore
    private val start = Instant.parse("2026-12-14T19:00:00Z")

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        store = RecordingStore(db.dataSource)
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun id(sql: String): Long =
        db.dataSource.connection.use { c ->
            c.createStatement().executeQuery("$sql RETURNING id").use { rs -> rs.next().let { rs.getLong(1) } }
        }

    private fun user() = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('a', 'A', 'x', 'user')")

    private fun station() = id("INSERT INTO live_station (origin_addon, name) VALUES ('m3u', 'ČT1')") to "ČT1"

    private fun programme(hours: Long = 0) =
        RecordedProgramme(
            "Zprávy",
            start.plus(Duration.ofHours(hours)),
            start.plus(Duration.ofHours(hours + 1)),
        )

    @Test
    fun cancellationAndRestore() {
        val user = user()
        val station = station()
        store.saveRule(user, station.first, "Zprávy", null)
        val rule = store.rules().single()
        val id = assertNotNull(store.schedule(user, rule.id, station, programme()))
        assertNull(store.schedule(user, rule.id, station, programme()), "not scheduled a second time")
        store.setStatus(id, RecordingStatus.CANCELLED)
        assertEquals(emptyList(), store.all(), "a cancelled one is not shown")
        assertNull(store.schedule(user, rule.id, station, programme()), "the rule does not reschedule a cancelled episode")
        assertEquals(id, store.schedule(user, null, station, programme()), "user yes")
        assertEquals(RecordingStatus.SCHEDULED, store.get(id)?.status)
        assertEquals("A" to "A", store.get(id)?.userName to rule.userName, "who scheduled the recording")
        store.move(id, start.plusSeconds(300), start.plusSeconds(3900))
        assertEquals(start.plusSeconds(300), store.open().single().start)
        store.saved(id, "/n/Zprávy.mkv", 100, complete = false)
        assertEquals(RecordingStatus.INCOMPLETE, store.get(id)?.status)
        assertEquals(emptyList(), store.open())
    }

    @Test
    fun ruleAndRecordingCount() {
        val user = user()
        val station = station()
        store.saveRule(user, station.first, "Zprávy", null)
        store.saveRule(user, station.first, "Zprávy", 2)
        val rule = store.rules().single()
        assertEquals(2, rule.keep)
        val ids = (0L..2L).map { store.schedule(user, rule.id, station, programme(it))!! }
        ids.take(2).forEach { store.saved(it, "/n/$it.mkv", 1, complete = true) }
        assertEquals(listOf(ids[1], ids[0]), store.saved(rule.id).map { it.id }, "newest first")
        store.deleteRule(rule.id)
        assertEquals(emptyList(), store.rules())
        assertEquals(listOf(ids[1], ids[0]), store.all().map { it.id }, "finished ones stay, pending ones disappear")
    }

    private fun sql(statement: String) {
        db.dataSource.connection.use { c -> c.createStatement().use { it.execute(statement) } }
    }

    @Test
    fun ageLimits() {
        val user = user()
        val station = station()
        val now = Instant.now()
        val later = now.plus(Duration.ofDays(31))
        val single = store.schedule(user, null, station, programme(0))!!
        store.saved(single, "/n/single.mkv", 1, complete = true)
        assertEquals(emptyList(), store.expired(later, 0, 0), "no limits, nothing expires")
        assertEquals(listOf(single), store.expired(later, 30, 0).map { it.id }, "the server default applies without a rule")
        assertEquals(emptyList(), store.expired(now, 30, 0), "not old enough yet")

        store.saveRule(user, station.first, "Zprávy", null, maxAgeDays = 0)
        val rule = store.rules().single()
        val never = store.schedule(user, rule.id, station, programme(1))!!
        store.saved(never, "/n/never.mkv", 1, complete = true)
        assertEquals(listOf(single), store.expired(later, 30, 0).map { it.id }, "a rule with 0 keeps its recordings")
        store.saveRule(user, station.first, "Zprávy", null, maxAgeDays = 10)
        assertEquals(10, store.rules().single().maxAgeDays)
        assertEquals(listOf(never), store.expired(later, 0, 0).map { it.id }, "own rule limit without a default")

        // Watched: the owner played the library item of the recording (matched by its file path).
        val library = id("INSERT INTO library (name, type) VALUES ('Nahrávky', 'videos')")
        val item =
            id(
                "INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) " +
                    "VALUES ($library, 'video', '/n/single', 'single', 'single', 1)",
            )
        sql("INSERT INTO media_file (item_id, path, size_bytes, modified_at, media_info) VALUES ($item, '/n/single.mkv', 1, now(), '{}')")
        assertEquals(emptyList(), store.expired(now.plus(Duration.ofDays(8)), 0, 7), "not watched yet")
        sql("INSERT INTO user_item_data (user_id, item_id, played, last_played_at) VALUES ($user, $item, true, now())")
        assertEquals(listOf(single), store.expired(now.plus(Duration.ofDays(8)), 0, 7).map { it.id }, "watched more than 7 days ago")
        assertEquals(emptyList(), store.expired(now.plus(Duration.ofDays(6)), 0, 7), "watched recently")
    }
}
