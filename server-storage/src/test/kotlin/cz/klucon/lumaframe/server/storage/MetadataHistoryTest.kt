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

/** Metadata history: triggers record scans, add-ons and manual edits with their author. */
class MetadataHistoryTest {
    private lateinit var db: Database
    private var item = 0L
    private var admin = 0L

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        admin = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('admin', 'Správce', 'x', 'admin')")
        val library = id("INSERT INTO library (name, type) VALUES ('F', 'movies')")
        item = id("INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) VALUES ($library, 'movie', '/f/a', 'A', 'A', 1)")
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

    private fun sql(statement: String) {
        db.dataSource.connection.use { c -> c.createStatement().use { it.execute(statement) } }
    }

    @Test
    fun recordsEverySource() {
        val history = MetadataHistoryStore(db.dataSource)
        sql("UPDATE item SET title = 'B', metadata_from = 'nfo' WHERE id = $item")
        sql("UPDATE item SET seen_scan = 2 WHERE id = $item")
        sql(
            "INSERT INTO item_provider_metadata (item_id, provider, provider_id, language, fields) " +
                "VALUES ($item, 'tmdb', '1', 'cs', '{\"plot\": \"X\"}')",
        )
        sql("UPDATE item_provider_metadata SET fields = '{\"plot\": \"Y\", \"poster\": \"p\"}' WHERE item_id = $item")
        OverrideStore(db.dataSource).set(item, mapOf("year" to "1999"), admin)

        val changes = history.list(item)
        assertEquals(listOf("year", "plot", "title"), changes.map { it.field }, "newest first, only real changes")
        val (year, plot, title) = changes
        assertEquals(Triple(null, "1999", "user"), Triple(year.oldValue, year.newValue, year.source))
        assertEquals("Správce", year.actor)
        assertEquals(Triple("\"X\"", "\"Y\"", "provider:tmdb"), Triple(plot.oldValue, plot.newValue, plot.source))
        assertNull(plot.actor)
        assertEquals(Triple("\"A\"", "\"B\"", "nfo"), Triple(title.oldValue, title.newValue, title.source))
        assertEquals(year, history.get(item, year.id))
        assertNull(history.get(item + 1, year.id), "a change belongs to its item")
    }

    @Test
    fun deletingAnItemWithEditsWorks() {
        OverrideStore(db.dataSource).set(item, mapOf("plot" to "\"Ruční\""), admin)
        sql("INSERT INTO item_field (item_id, field, value, source) VALUES ($item, 'tagline', '\"T\"', 'nfo')")
        sql("DELETE FROM item WHERE id = $item")
        assertEquals(emptyList(), MetadataHistoryStore(db.dataSource).list(item), "the history goes with the item")
    }
}
