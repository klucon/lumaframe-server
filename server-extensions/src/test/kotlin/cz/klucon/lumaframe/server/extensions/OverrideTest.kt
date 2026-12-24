/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.storage.CatalogQueries
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ItemSort
import cz.klucon.lumaframe.server.storage.OverrideStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class OverrideTest {
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
    }

    private fun sql(text: String) = db.dataSource.connection.use { c -> c.createStatement().use { it.execute(text) } }

    @Test
    fun manualEditWinsAndCanBeReverted() {
        db = TestDatabase.fresh()
        val lib = SetupStore(db.dataSource).createLibrary("Filmy", LibraryType.MOVIES, listOf("/media/filmy"))
        sql(
            "INSERT INTO item (library_id, kind, path, title, sort_title, year, plot, metadata_from, seen_scan) VALUES " +
                "(${lib.id}, 'movie', '/a', 'Název z NFO', 'a', 2000, 'Popis z NFO', 'nfo', 1)",
        )
        sql("INSERT INTO item_genre (item_id, genre, label) SELECT id, 'comedy', 'Komedie' FROM item")
        sql("INSERT INTO item_field (item_id, field, value, source) SELECT id, 'tagline', '\"Slogan z NFO\"', 'nfo' FROM item")
        val id =
            db.dataSource.connection.use { c ->
                c.createStatement().executeQuery("SELECT id FROM item").use {
                    it.next()
                    it.getLong(1)
                }
            }
        val store = OverrideStore(db.dataSource)
        val catalog = CatalogQueries(db.dataSource)
        assertEquals(
            true,
            store.set(
                id,
                mapOf(
                    "title" to "\"Můj název\"",
                    "year" to "1999",
                    "plot" to "\"Můj popis\"",
                    "genres" to "[\"drama\"]",
                    "tagline" to "\"Můj slogan\"",
                ),
            ),
        )
        val d = catalog.detail(id)!!
        assertEquals("Můj název" to 1999, d.summary.title to d.summary.year)
        assertEquals("Můj popis", d.plot)
        assertEquals(setOf("drama"), d.genres.keys)
        assertEquals("user", d.fields["tagline"]?.source)
        assertEquals(listOf("Můj název"), catalog.page(lib.id, null, ItemSort.TITLE, null, 10, genre = "drama").items.map { it.title })
        assertEquals(emptyList(), catalog.page(lib.id, null, ItemSort.TITLE, null, 10, genre = "comedy").items, "manual genres win")
        assertEquals(listOf("drama" to 1), catalog.genres(lib.id).map { it.key to it.count })

        assertEquals(true, store.remove(id, "title"))
        assertEquals(true, store.remove(id, "genres"))
        assertEquals(false, store.remove(id, "genres"))
        val back = catalog.detail(id)!!
        assertEquals("Název z NFO", back.summary.title, "undo is immediate, without a scan")
        assertEquals(setOf("comedy"), back.genres.keys)
        assertEquals("Můj popis", back.plot, "other edits stay")
        assertEquals(false, store.set(999_999, mapOf("title" to "\"x\"")), "non-existent item")
    }
}
