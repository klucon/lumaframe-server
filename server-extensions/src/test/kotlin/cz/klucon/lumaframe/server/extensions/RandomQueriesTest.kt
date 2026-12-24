/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.RandomQueries
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class RandomQueriesTest {
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
    }

    private fun sql(text: String) = db.dataSource.connection.use { c -> c.createStatement().use { it.execute(text) } }

    @Test
    fun randomOnlyWithImageAndEpisodesUnderSeries() {
        db = TestDatabase.fresh()
        val lib = SetupStore(db.dataSource).createLibrary("Mix", LibraryType.MIXED, listOf("/media/mix"))
        sql(
            "INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) VALUES " +
                "(${lib.id}, 'movie', '/a', 'S pozadím', 'a', 1), (${lib.id}, 'movie', '/b', 'Bez obrázku', 'b', 1), " +
                "(${lib.id}, 'series', '/s', 'Seriál', 's', 1)",
        )
        sql(
            "INSERT INTO item_image (item_id, kind, path) SELECT id, k, '/x/' || k FROM item, " +
                "(VALUES ('poster'), ('fanart')) v(k) WHERE title = 'S pozadím'",
        )
        sql(
            "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, season_number, seen_scan) " +
                "SELECT ${lib.id}, id, 'season', '/s/1', 'Řada 1', '1', 1, 1 FROM item WHERE title = 'Seriál'",
        )
        sql(
            "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, season_number, episode_number, seen_scan) " +
                "SELECT ${lib.id}, id, 'episode', '/s/1/' || n, 'Díl ' || n, n::text, 1, n, 1 FROM item, generate_series(1, 3) n " +
                "WHERE title = 'Řada 1'",
        )
        val random = RandomQueries(db.dataSource)
        assertEquals(listOf("S pozadím"), random.random(lib.id, 5, withBackdrop = true).map { it.title })
        assertEquals(listOf("S pozadím"), random.random(lib.id, 5, withBackdrop = false).map { it.title }, "only with an image")
        val series =
            db.dataSource.connection.use { c ->
                c.createStatement().executeQuery("SELECT id FROM item WHERE title = 'Seriál'").use {
                    it.next()
                    it.getLong(1)
                }
            }
        assertEquals(3, random.episodes(series).size, "episodes through seasons")
    }
}
