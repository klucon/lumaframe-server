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
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Webhook targets and event data. */
class WebhookStoreTest {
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
        db.dataSource.connection.use { c ->
            c.createStatement().executeQuery("$sql RETURNING id").use {
                it.next()
                it.getLong(1)
            }
        }

    @Test
    fun targets() {
        val store = WebhookStore(db.dataSource)
        val hook = store.create("Home Assistant", "http://ha.local:8123/api/webhook/x", listOf("playback.started"), true)
        assertEquals(48, hook.secret.length)
        assertTrue(store.update(hook.id, "HA", hook.url, listOf("playback.started", "playback.stopped"), false))
        assertEquals(listOf("playback.started", "playback.stopped"), store.get(hook.id)!!.events)
        assertTrue(store.rotateSecret(hook.id))
        assertNotEquals(hook.secret, store.get(hook.id)!!.secret)
        store.delivered(hook.id, null, "Connection refused")
        store.get(hook.id)!!.let {
            assertNull(it.lastStatus)
            assertEquals("Connection refused", it.lastError)
        }
        store.delivered(hook.id, 204, null)
        assertEquals(204, store.get(hook.id)!!.lastStatus)
        assertTrue(store.delete(hook.id))
        assertFalse(store.delete(hook.id))
    }

    @Test
    fun feed() {
        val feed = WebhookFeedQueries(db.dataSource)
        val before = Instant.now().minusSeconds(1)
        val library = id("INSERT INTO library (name, type) VALUES ('Seriály', 'shows')")
        val series =
            id(
                "INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) " +
                    "VALUES ($library, 'series', '/s', 'Seriál', 'Seriál', 1)",
            )
        val season =
            id(
                "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, season_number, seen_scan) " +
                    "VALUES ($library, $series, 'season', '/s/1', 'Řada 1', 'Řada 1', 1, 1)",
            )
        val episode =
            id(
                "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, episode_number, seen_scan) " +
                    "VALUES ($library, $season, 'episode', '/s/1/e2', 'Díl', 'Díl', 2, 1)",
            )
        val item = feed.item(episode)!!
        assertEquals(Triple("Seriál", 1, 2), Triple(item.seriesTitle, item.season, item.episode))

        val (count, items) = feed.added(before, Instant.now().plusSeconds(1), 1)
        assertEquals(2, count, "series and episode, not the season")
        assertEquals(listOf(series), items.map { it.id }, "only the first, oldest first")
        assertEquals(0, feed.added(Instant.now().plus(Duration.ofMinutes(1)), Instant.now().plus(Duration.ofMinutes(2)), 5).first)

        id(
            "INSERT INTO live_recording (station_name, title, start_at, stop_at, status, finished_at) " +
                "VALUES ('ČT1', 'Zprávy', now(), now(), 'done', now())",
        )
        id("INSERT INTO live_recording (station_name, title, start_at, stop_at, status) VALUES ('ČT1', 'Plán', now(), now(), 'scheduled')")
        assertEquals(listOf("Zprávy"), feed.recordings(before).map { it.title })
    }
}
