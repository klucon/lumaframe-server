/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Library catalogue export: top-level titles, genres, IDs and the watch state of one profile. */
class LibraryExportQueriesTest {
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
            c.createStatement().executeQuery("$sql RETURNING id").use { rs -> rs.next().let { rs.getLong(1) } }
        }

    private fun sql(statement: String) {
        db.dataSource.connection.use { c -> c.createStatement().use { it.execute(statement) } }
    }

    private fun item(
        library: Long,
        kind: String,
        title: String,
        parent: Long? = null,
    ) = id(
        "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, seen_scan) " +
            "VALUES ($library, ${parent ?: "NULL"}, '$kind', '/x/$title', '$title', '$title', 1)",
    )

    @Test
    fun export() {
        val user = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('a', 'A', 'x', 'user')")
        val library = id("INSERT INTO library (name, type) VALUES ('Mix', 'movies')")
        val other = id("INSERT INTO library (name, type) VALUES ('Jiná', 'movies')")
        val movie = item(library, "movie", "Alfa")
        sql("INSERT INTO item_genre (item_id, genre, label) VALUES ($movie, 'drama', 'Drama'), ($movie, 'action', 'Akční')")
        sql("INSERT INTO external_id (item_id, provider, value) VALUES ($movie, 'tmdb', '1'), ($movie, 'imdb', 'tt1')")
        sql("INSERT INTO user_item_data (user_id, item_id, played, play_count) VALUES ($user, $movie, true, 3)")
        val series = item(library, "series", "Beta")
        val season = item(library, "season", "Beta S1", series)
        val e1 = item(library, "episode", "Beta 1", season)
        item(library, "episode", "Beta 2", season)
        sql("INSERT INTO user_item_data (user_id, item_id, played) VALUES ($user, $e1, true)")
        item(other, "movie", "Gama")

        val rows = LibraryExportQueries(db.dataSource).export(library, user, null)
        assertEquals(listOf("Alfa", "Beta"), rows.map { it.title }, "only top-level titles of the library")
        val alfa = rows[0]
        assertEquals(listOf("Akční", "Drama"), alfa.genres)
        assertEquals(mapOf("imdb" to "tt1", "tmdb" to "1"), alfa.externalIds)
        assertEquals(true to 3, alfa.played to alfa.playCount)
        assertEquals(2 to 1, rows[1].episodes to rows[1].watchedEpisodes)
        val profile = id("INSERT INTO user_profile (user_id, name) VALUES ($user, 'Děti')")
        assertEquals(false, LibraryExportQueries(db.dataSource).export(library, user, profile)[0].played, "watch state of the profile")
    }
}
