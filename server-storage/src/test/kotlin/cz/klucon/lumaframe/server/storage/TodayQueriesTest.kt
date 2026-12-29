/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** #449 and #440/#443: the viewer's genres, unwatched picks, most watched channels and exact title lookup. */
class TodayQueriesTest {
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
        year: Int? = null,
    ) = id(
        "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, year, seen_scan) " +
            "VALUES ($library, ${parent ?: "NULL"}, '$kind', '/$title/$kind/${parent ?: 0}/${year ?: 0}', " +
            "'$title', '$title', ${year ?: "NULL"}, 1) RETURNING id",
    )

    @Test
    fun genresPicksAndChannels() {
        val user = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('a', 'A', 'x', 'user') RETURNING id")
        val library = id("INSERT INTO library (name, type) VALUES ('Vše', 'mixed') RETURNING id")
        val series = item(library, "series", "Seriál")
        val season = item(library, "season", "Řada 1", series)
        val episode = item(library, "episode", "Díl 1", season)
        val seen = item(library, "movie", "Viděný")
        val comedy = item(library, "movie", "Komedie")
        val drama = item(library, "movie", "Drama")
        val other = item(library, "series", "Jiný seriál")
        exec(
            "INSERT INTO item_genre (item_id, genre, label) VALUES ($series, 'comedy', 'Komedie'), ($seen, 'comedy', 'Komedie'), " +
                "($comedy, 'comedy', 'Komedie'), ($drama, 'drama', 'Drama')",
        )
        val data = UserDataStore(db.dataSource)
        data.setPlayed(user, null, episode, true)
        data.setPlayed(user, null, seen, true)
        val q = TodayQueries(db.dataSource)

        assertEquals(listOf(WatchedGenre("comedy", "Komedie", 2)), q.genres(user, null, 5))
        val picks = q.picks(user, null, listOf(library), listOf("comedy"), 10)
        // A started series and a watched film are not picks; a film of the watched genre comes first.
        assertEquals(comedy, picks.first())
        assertEquals(setOf(comedy, drama, other), picks.toSet())

        val station = id("INSERT INTO live_station (origin_addon, name) VALUES ('m3u', 'ČT1') RETURNING id")
        WatchStatsStore(db.dataSource).liveStart(user, null, station, "ČT1", 60_000)
        assertEquals(listOf(station), q.stations(user, null, 3))
    }

    @Test
    fun exactTitleLookup() {
        val library = id("INSERT INTO library (name, type) VALUES ('Filmy', 'movies') RETURNING id")
        val a = item(library, "movie", "Anděl Páně", year = 2005)
        item(library, "movie", "Dvojník", year = 1990)
        item(library, "movie", "Dvojník", year = 2013)
        val q = StreamletQueries(db.dataSource)
        assertEquals(listOf(a), q.idsByTitle(listOf(library), listOf("movie"), "anděl páně", null, 2))
        assertEquals(2, q.idsByTitle(listOf(library), listOf("movie"), "Dvojník", null, 2).size)
        assertEquals(1, q.idsByTitle(listOf(library), listOf("movie"), "Dvojník", 2013, 2).size)
        assertEquals(emptyList(), q.idsByTitle(listOf(library), listOf("movie"), "Anděl", null, 2))
    }
}
