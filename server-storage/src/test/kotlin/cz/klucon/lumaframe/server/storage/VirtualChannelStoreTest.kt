/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #444: virtual channels of the profile and the titles they broadcast (genre of an episode = genre of its series). */
class VirtualChannelStoreTest {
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

    private fun exec(sql: String) {
        db.dataSource.connection.use { c -> c.createStatement().use { it.execute(sql) } }
    }

    private fun item(
        library: Long,
        kind: String,
        title: String,
        parent: Long? = null,
        minutes: Int? = null,
    ): Long {
        val id =
            id(
                "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, episode_number, seen_scan) " +
                    "VALUES ($library, ${parent ?: "NULL"}, '$kind', '/$title', '$title', '$title', 1, 1) RETURNING id",
            )
        minutes?.let {
            exec(
                "INSERT INTO media_file (item_id, path, size_bytes, modified_at, media_info) " +
                    "VALUES ($id, '/f/$title.mkv', 1, now(), '{\"durationMs\": ${it * 60_000L}}')",
            )
        }
        return id
    }

    @Test
    fun channelsAndEntries() {
        val user = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('a', 'A', 'x', 'user') RETURNING id")
        val library = id("INSERT INTO library (name, type) VALUES ('Vše', 'mixed') RETURNING id")
        val comedy = item(library, "movie", "Komedie", minutes = 95)
        item(library, "movie", "Drama", minutes = 120)
        item(library, "movie", "Bez souboru")
        val series = item(library, "series", "Seriál")
        val season = item(library, "season", "Řada 1", series)
        val episode = item(library, "episode", "Díl 1", season, minutes = 25)
        exec("INSERT INTO item_genre (item_id, genre, label) VALUES ($comedy, 'comedy', 'Komedie'), ($series, 'comedy', 'Komedie')")
        val store = VirtualChannelStore(db.dataSource)

        val all = store.entries(listOf(library), null)
        assertEquals(3, all.size, "a title without a file has no length")
        val comedies = store.entries(listOf(library), "comedy")
        assertEquals(setOf(comedy, episode), comedies.map { it.itemId }.toSet())
        assertEquals(series, comedies.single { it.itemId == episode }.seriesId)

        val channel = store.add(user, null, "Moje komedie", library, "comedy")!!
        assertEquals(listOf("Moje komedie"), store.list(user, null).map { it.name })
        assertEquals(emptyList(), store.list(user, 999).map { it.name }, "another profile")
        assertNull(store.get(user, 999, channel))
        assertTrue(store.remove(user, null, channel))
        assertEquals(emptyList(), store.list(user, null))
    }
}
