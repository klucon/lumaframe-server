/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.CheckQueries
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.HealthQueries
import cz.klucon.lumaframe.server.storage.IgnoreStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.time.LocalDate
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Series: season 1 with 4 episodes (the 4th not aired yet), season 2 with 2 episodes, a special. */
private class FakeSeasons : MetadataProvider {
    override val manifest =
        ExtensionManifest(
            "fake",
            "Fake",
            "1",
            "Test",
            null,
            emptyMap(),
            setOf(ExtensionPoint.METADATA),
            setOf(LibraryType.MIXED),
            listOf("example.org"),
        )

    override fun metadata(
        request: MetadataRequest,
        context: ExtensionContext,
    ): MetadataResult? = null

    override fun seasons(
        providerId: String,
        context: ExtensionContext,
    ) = listOf(SeasonInfo(0, "Speciály", 1), SeasonInfo(1, "Řada 1", 4), SeasonInfo(2, "Řada 2", 2))

    override fun seasonEpisodes(
        providerId: String,
        season: Int,
        context: ExtensionContext,
    ) = when (season) {
        1 ->
            listOf(
                EpisodeInfo(1, "A", "2020-01-01"),
                EpisodeInfo(2, "B", "2020-01-08"),
                EpisodeInfo(3, "C", "2020-01-15"),
                EpisodeInfo(4, "D", "2030-01-01"),
            )
        2 -> listOf(EpisodeInfo(1, "E", "2021-01-01"), EpisodeInfo(2, "F", "2021-01-08"))
        else -> listOf(EpisodeInfo(1, "S", "2019-01-01"))
    }
}

class LibraryCheckTest {
    private val dir = createTempDirectory("lumaframe-check")
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
        dir.toFile().deleteRecursively() // only the test's own temporary folder
    }

    private fun sql(text: String) = db.dataSource.connection.use { c -> c.createStatement().use { it.execute(text) } }

    @Test
    fun duplicatesMultipleFilesMissingEpisodesAndIgnoring() {
        db = TestDatabase.fresh()
        val setup = SetupStore(db.dataSource)
        val lib = setup.createLibrary("Děti", LibraryType.MIXED, listOf("/media/deti"))
        sql(
            "INSERT INTO item (library_id, kind, path, title, sort_title, year, seen_scan) VALUES " +
                "(${lib.id}, 'movie', '/a', 'Film', 'a', 2000, 1), (${lib.id}, 'movie', '/b', 'Film kopie', 'b', 2000, 1), " +
                "(${lib.id}, 'series', '/s', 'Seriál', 's', NULL, 1)",
        )
        sql(
            "INSERT INTO item_provider_metadata (item_id, provider, provider_id, language) " +
                "SELECT id, 'fake', CASE kind WHEN 'series' THEN '9' ELSE '7' END, 'cs' FROM item",
        )
        sql(
            "INSERT INTO media_file (item_id, path, size_bytes, modified_at) SELECT id, path || v, 1, now() " +
                "FROM item, (VALUES ('/1.mkv'), ('/2.mkv')) AS x(v) WHERE title = 'Film'",
        )
        sql(
            "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, season_number, seen_scan) " +
                "SELECT ${lib.id}, id, 'season', '/s/1', 'Řada 1', '1', 1, 1 FROM item WHERE kind = 'series'",
        )
        // Episode 1 and a file with two episodes (2–3) – season 1 is complete, season 2 is missing entirely.
        sql(
            "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, season_number, episode_number, " +
                "episode_end, seen_scan) " +
                "SELECT ${lib.id}, id, 'episode', v.p, v.p, v.p, 1, v.e, v.x, 1 FROM item, " +
                "(VALUES ('/s/1/e1', 1, NULL::int), ('/s/1/e2-3', 2, 3)) AS v(p, e, x) WHERE kind = 'season'",
        )
        val registry = ExtensionRegistry(listOf(FakeSeasons()), ExtensionStore(db.dataSource), SecretBox.openOrCreate(dir), "test")
        registry.update("fake", ExtensionChange(enabled = true))
        val check =
            LibraryCheck(
                registry,
                CheckQueries(db.dataSource),
                HealthQueries(db.dataSource),
                IgnoreStore(db.dataSource),
                { setup.libraries() },
            ) { LocalDate.of(2026, 11, 20) }

        fun codes() =
            check
                .run(lib.id)!!
                .findings
                .filterNot { it.second }
                .map { it.first }

        val found = codes()
        assertEquals(2, found.count { it.code == "duplicate" }, "both copies")
        assertEquals("2", found.single { it.code == "multiple-files" }.detail, "a movie with two files")
        val missing = found.filter { it.code == "missing-episodes" }
        assertEquals(listOf("S02|2|2|"), missing.map { it.detail }, "season 1 complete (episode 4 not aired), season 2 missing")

        check.ignore(lib.id, "missing-episodes", missing.single().key, true)
        assertEquals(0, codes().count { it.code == "missing-episodes" }, "ignored finding")
        assertEquals(
            true,
            check
                .run(lib.id)!!
                .findings
                .single { it.first.code == "missing-episodes" }
                .second,
        )
        check.ignore(lib.id, "missing-episodes", missing.single().key, false)
        assertEquals(1, codes().count { it.code == "missing-episodes" })
    }
}
