/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Watch statistics and Year in review: library and live TV, series through episodes, profile and year. */
class WatchStatsStoreTest {
    private lateinit var db: Database
    private val zone = ZoneId.of("Europe/Prague")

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
    ) = id(
        "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, seen_scan) " +
            "VALUES ($library, ${parent ?: "NULL"}, '$kind', '/$title', '$title', '$title', 1) RETURNING id",
    )

    private fun watched(
        user: Long,
        item: Long,
        at: String,
        minutes: Long,
    ) = exec(
        "INSERT INTO playback_history (user_id, item_id, title, started_at, watched_ms) " +
            "VALUES ($user, $item, 'x', '$at', ${minutes * MINUTE})",
    )

    @Test
    fun yearInReview() {
        val user = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('a', 'A', 'x', 'user') RETURNING id")
        val library = id("INSERT INTO library (name, type) VALUES ('Vše', 'mixed') RETURNING id")
        val series = item(library, "series", "Seriál")
        val season = item(library, "season", "Řada 1", series)
        val e1 = item(library, "episode", "Díl 1", season)
        val e2 = item(library, "episode", "Díl 2", season)
        val movie = item(library, "movie", "Film")
        exec("INSERT INTO item_genre (item_id, genre, label) VALUES ($series, 'comedy', 'Komedie'), ($movie, 'drama', 'Drama')")
        watched(user, e1, "2026-03-02T20:00:00Z", 40)
        watched(user, e2, "2026-03-02T21:00:00Z", 45)
        watched(user, movie, "2026-11-20T19:00:00Z", 100)
        watched(user, movie, "2025-12-31T22:00:00Z", 30) // another year
        val station = id("INSERT INTO live_station (origin_addon, name) VALUES ('m3u', 'ČT1') RETURNING id")
        val store = WatchStatsStore(db.dataSource)
        val row = store.liveStart(user, null, station, "ČT1", 20 * MINUTE)
        store.liveAdd(row, 10 * MINUTE)
        exec("UPDATE live_watch_history SET started_at = '2026-11-20T18:00:00Z' WHERE id = $row")

        val s = store.stats(user, null, 2026, zone)
        assertEquals(185 * MINUTE, s.libraryMs)
        assertEquals(30 * MINUTE, s.liveMs)
        assertEquals(3, s.titles)
        assertEquals(2, s.days)
        assertEquals(listOf(series), s.series.map { it.itemId })
        assertEquals(2, s.series.single().episodes)
        assertEquals(listOf(movie), s.movies.map { it.itemId })
        assertEquals(listOf("ČT1"), s.stations.map { it.name })
        assertEquals(listOf("Drama", "Komedie"), s.genres.map { it.name })
        assertEquals(LocalDate.of(2026, 11, 20) to 130 * MINUTE, s.bestDay)
        assertEquals(85 * MINUTE, s.months[2].libraryMs)
        assertEquals(30 * MINUTE, s.months[10].liveMs)
        assertEquals(listOf(2026, 2025), s.years)
        assertEquals(LocalDate.of(2025, 12, 31), s.since)
        assertEquals(130 * MINUTE, s.weekdays[4], "Friday 20 Nov: movie + ČT1")
        assertEquals(0, store.stats(user, 999, 2026, zone).days, "another profile")
    }

    @Test
    fun deletedProfileDoesNotPassHistoryToMain() {
        // profile_id NULL = the main profile – the history of a deleted profile must not be attributed to it
        val user = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('b', 'B', 'x', 'user') RETURNING id")
        val profile = id("INSERT INTO user_profile (user_id, name) VALUES ($user, 'Děti') RETURNING id")
        val library = id("INSERT INTO library (name, type) VALUES ('Filmy', 'movies') RETURNING id")
        val movie = item(library, "movie", "Pohádka")
        exec(
            "INSERT INTO playback_history (user_id, profile_id, item_id, title, started_at, watched_ms) " +
                "VALUES ($user, $profile, $movie, 'x', '2026-05-01T10:00:00Z', ${50 * MINUTE})",
        )
        exec("DELETE FROM user_profile WHERE id = $profile")

        val main = WatchStatsStore(db.dataSource).stats(user, null, 2026, zone)
        assertEquals(0L, main.libraryMs)
        assertEquals(0L, id("SELECT count(*) FROM playback_history WHERE user_id = $user"))
    }

    private companion object {
        const val MINUTE = 60_000L
    }
}
