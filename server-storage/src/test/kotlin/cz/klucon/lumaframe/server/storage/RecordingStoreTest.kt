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
}
