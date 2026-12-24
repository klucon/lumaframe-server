/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class MovedItemsTest {
    private val db = TestDatabase.fresh()
    private val store = CatalogStore(db.dataSource)

    @BeforeTest
    fun setUp() {
        sql("INSERT INTO library (id, name, type) OVERRIDING SYSTEM VALUE VALUES (1, 'Seriály', 'shows'), (2, 'Děti', 'shows')")
        sql(
            "INSERT INTO user_account (id, username, display_name, password_hash, role) OVERRIDING SYSTEM VALUE " +
                "VALUES (1, 'a', 'A', 'x', 'admin')",
        )
    }

    @AfterTest
    fun close() = db.close()

    private fun sql(text: String) = db.dataSource.connection.use { c -> c.createStatement().use { it.execute(text) } }

    private fun value(query: String): String? =
        db.dataSource.connection.use { c ->
            c.createStatement().use { st -> st.executeQuery(query).use { if (it.next()) it.getString(1) else null } }
        }

    private fun entry(
        kind: String,
        path: String,
        parent: String?,
        number: Int? = null,
        ids: Map<String, String> = emptyMap(),
        size: Long? = null,
    ) = CatalogEntry(
        kind = kind,
        path = path,
        parentPath = parent,
        title = path,
        year = null,
        originalTitle = null,
        plot = null,
        season = if (kind == "series") null else 1,
        episode = number,
        episodeEnd = null,
        identified = true,
        fromNfo = false,
        ids = ids,
        images = emptyMap(),
        files = listOfNotNull(size?.let { CatalogFile("$path.mkv", it, Instant.ofEpochSecond(1_700_000_000 + it), null, 1) }),
    )

    /** A series of two episodes in the folder [root]; [sizes] = the episode file sizes. */
    private fun series(
        root: String,
        sizes: List<Long> = listOf(101, 102),
        ids: Map<String, String> = emptyMap(),
    ) = listOf(entry("series", root, null, ids = ids), entry("season", "$root/S1", root)) +
        sizes.mapIndexed { i, size -> entry("episode", "$root/S1/${i + 1}", "$root/S1", i + 1, size = size) }

    private fun id(path: String) = value("SELECT id FROM item WHERE path = '$path'")!!.toLong()

    /** The first episode watched, the second in progress, the series in My list, one history entry. */
    private fun watch(root: String) {
        sql(
            "INSERT INTO user_item_data (user_id, item_id, position_ms, played, play_count) VALUES " +
                "(1, ${id("$root/S1/1")}, 0, true, 2), (1, ${id("$root/S1/2")}, 5000, false, 0)",
        )
        sql("INSERT INTO favorite (user_id, item_id) VALUES (1, ${id(root)})")
        sql("INSERT INTO playback_history (user_id, item_id, title) VALUES (1, ${id("$root/S1/1")}, 'Díl')")
    }

    private fun assertMoved(root: String) {
        assertEquals("2", value("SELECT play_count FROM user_item_data WHERE item_id = ${id("$root/S1/1")} AND played"))
        assertEquals("5000", value("SELECT position_ms FROM user_item_data WHERE item_id = ${id("$root/S1/2")}"))
        assertEquals("1", value("SELECT count(*) FROM favorite WHERE item_id = ${id(root)}"))
        assertEquals("1", value("SELECT count(*) FROM playback_history WHERE item_id = ${id("$root/S1/1")}"))
        assertEquals("0", value("SELECT count(*) FROM detached_item"), "set-aside data is deleted after the return")
    }

    @Test
    fun moveToOtherLibraryScanningOriginalFirst() {
        store.upsert(1, 1, series("/s/A"))
        watch("/s/A")
        store.removeUnseen(1, 2)
        assertEquals("0", value("SELECT count(*) FROM user_item_data"))
        store.upsert(2, 3, series("/d/A {tmdb-5}"))
        store.removeUnseen(2, 3)
        assertMoved("/d/A {tmdb-5}")
    }

    @Test
    fun moveToOtherLibraryScanningNewFirst() {
        store.upsert(1, 1, series("/s/A"))
        watch("/s/A")
        store.upsert(2, 2, series("/d/A"))
        store.removeUnseenUnder(2, 2, listOf("/d/A"))
        store.removeUnseenUnder(1, 3, listOf("/s/A"))
        assertMoved("/d/A")
    }

    private fun seasonOf(path: String) =
        value("SELECT s.season_number FROM item e JOIN item s ON s.id = e.parent_id WHERE e.path = '$path'")

    @Test
    fun manualAssignmentSurvivesRenameAndScans() {
        // an episode from file 1×02 manually as 3×07 is in the catalog under season 3 – right away, after a scan and after a rename
        val mapping = EpisodeMappingStore(db.dataSource)
        store.upsert(1, 1, series("/s/A"))
        mapping.set(id("/s/A/S1/2"), 3, 7, null)
        sql(
            "INSERT INTO item_provider_metadata (item_id, provider, provider_id, language, manual) VALUES (${id(
                "/s/A",
            )}, 'tmdb', '42', '', TRUE)",
        )
        assertEquals("1" to "3", seasonOf("/s/A/S1/1") to seasonOf("/s/A/S1/2"))
        val season = value("SELECT id FROM item WHERE kind = 'season' AND season_number = 3")
        store.upsert(1, 2, series("/s/A"))
        store.removeUnseen(1, 2)
        assertEquals("3", seasonOf("/s/A/S1/2"))
        assertEquals(season, value("SELECT id FROM item WHERE kind = 'season' AND season_number = 3"), "the season stays the same")

        store.upsert(1, 3, series("/s/B"))
        store.removeUnseen(1, 3)
        assertEquals("3", seasonOf("/s/B/S1/2"))
        assertEquals("3×7", value("SELECT season || '×' || episode FROM episode_mapping WHERE item_id = ${id("/s/B/S1/2")}"))
        assertEquals("42", value("SELECT provider_id FROM item_provider_metadata WHERE item_id = ${id("/s/B")} AND manual AND stale"))
        assertEquals("0", value("SELECT count(*) FROM detached_item"))

        mapping.clear(id("/s/B/S1/2"))
        assertEquals("1", seasonOf("/s/B/S1/2"), "after removal back by the file")
        assertEquals("1", value("SELECT count(*) FROM item WHERE kind = 'season'"), "an empty season disappears")
    }

    @Test
    fun singleSeasonEpisodeMovesToExisting() {
        val mapping = EpisodeMappingStore(db.dataSource)
        val nine = entry("season", "/s/A/S9", "/s/A").copy(season = 9)
        val all = series("/s/A") + nine + entry("episode", "/s/A/S9/9", "/s/A/S9", 9, size = 109).copy(season = 9)
        store.upsert(1, 1, all)
        val first = id("/s/A/S1")
        mapping.set(id("/s/A/S9/9"), 1, 3, null)
        for (scan in 2L..3L) {
            assertEquals(first.toString(), value("SELECT parent_id FROM item WHERE path = '/s/A/S9/9'"))
            assertEquals("1", value("SELECT count(*) FROM item WHERE kind = 'season'"))
            store.upsert(1, scan, all)
            store.removeUnseenUnder(1, scan, listOf("/s/A"))
        }
        assertEquals(
            listOf("9", "9"),
            mapping.episodes(id("/s/A")).last().let { listOf("${it.season}", "${it.episode}") },
            "numbers from the file",
        )
    }

    @Test
    fun renameInSameLibrary() {
        store.upsert(1, 1, series("/s/A"))
        watch("/s/A")
        store.upsert(1, 2, series("/s/B"))
        store.removeUnseen(1, 2)
        assertMoved("/s/B")
    }

    @Test
    fun otherFilesRecognisedByExternalId() {
        store.upsert(1, 1, series("/s/A", ids = mapOf("tmdb" to "5")))
        watch("/s/A")
        store.removeUnseen(1, 2)
        store.upsert(2, 3, series("/d/X", sizes = listOf(901, 902), ids = mapOf("tmdb" to "6")))
        store.removeUnseen(2, 3)
        assertEquals("0", value("SELECT count(*) FROM user_item_data"), "another series")
        store.upsert(2, 4, series("/d/A", sizes = listOf(801, 802), ids = mapOf("tmdb" to "5")))
        store.removeUnseen(2, 4)
        assertMoved("/d/A")
    }

    @Test
    fun otherMovieOfSameCollectionDoesNotGetData() {
        store.upsert(1, 1, listOf(entry("movie", "/f/1", null, ids = mapOf("tmdb" to "1", "tmdbset" to "9"), size = 11)))
        sql("INSERT INTO user_item_data (user_id, item_id, played) VALUES (1, ${id("/f/1")}, true)")
        store.removeUnseen(1, 2)
        store.upsert(1, 3, listOf(entry("movie", "/f/2", null, ids = mapOf("tmdb" to "2", "tmdbset" to "9"), size = 22)))
        store.removeUnseen(1, 3)
        assertEquals("0", value("SELECT count(*) FROM user_item_data"))
        store.upsert(1, 4, listOf(entry("movie", "/f/1b", null, ids = mapOf("tmdb" to "1", "tmdbset" to "9"), size = 33)))
        store.removeUnseen(1, 4)
        assertEquals("1", value("SELECT count(*) FROM user_item_data WHERE item_id = ${id("/f/1b")}"))
    }

    @Test
    fun newerDataWinsAndTooOldIsDeleted() {
        store.upsert(1, 1, series("/s/A"))
        watch("/s/A")
        store.upsert(2, 2, series("/d/A"))
        sql("INSERT INTO user_item_data (user_id, item_id, position_ms, played) VALUES (1, ${id("/d/A/S1/2")}, 9000, false)")
        store.removeUnseen(1, 3)
        assertEquals("9000", value("SELECT position_ms FROM user_item_data WHERE item_id = ${id("/d/A/S1/2")}"))
        store.removeUnseen(2, 4)
        assertEquals("true", value("SELECT (count(*) > 0)::text FROM detached_item"))
        sql("UPDATE detached_item SET detached_at = now() - interval '91 days'")
        store.upsert(1, 5, series("/s/A"))
        store.removeUnseen(1, 5)
        assertEquals("0", value("SELECT count(*) FROM user_item_data"))
        assertEquals("0", value("SELECT count(*) FROM detached_item_data"))
    }
}
