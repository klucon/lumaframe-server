/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.CatalogQueries
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.EpisodeMappingStore
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.MatchFilter
import cz.klucon.lumaframe.server.storage.MediaManagerQueries
import cz.klucon.lumaframe.server.storage.ProviderMetadataStore
import cz.klucon.lumaframe.server.storage.RemoteImageStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Provider: finds a title with an ID from [MetadataRequest.ids] ("fake") under that ID, otherwise under "1" with the year 1999. */
private class FakeFinder : MetadataProvider {
    override val manifest =
        ExtensionManifest(
            "fake",
            "Fake",
            "1",
            "Test",
            null,
            emptyMap(),
            setOf(ExtensionPoint.METADATA),
            setOf(LibraryType.MOVIES),
            listOf("example.org"),
        )

    override fun metadata(
        request: MetadataRequest,
        context: ExtensionContext,
    ): MetadataResult {
        val id = request.ids["fake"] ?: "1"
        return MetadataResult(id, mapOf("title" to JsonPrimitive("Titul $id"), "year" to JsonPrimitive(if (id == "1") 1999 else 2005)))
    }

    override fun search(
        kind: String,
        query: String,
        year: Int?,
        context: ExtensionContext,
    ) = listOf(SearchHit("77", "Výsledek $query", null, year, null, null))
}

/** Series: season 1 with three episodes and the special S00E01. */
private class FakeSeries : MetadataProvider {
    override val manifest =
        ExtensionManifest(
            "fake",
            "Fake",
            "1",
            "Test",
            null,
            emptyMap(),
            setOf(ExtensionPoint.METADATA),
            setOf(LibraryType.SHOWS),
            listOf("example.org"),
        )

    private fun title(t: String) = mapOf("title" to JsonPrimitive(t))

    override fun metadata(
        request: MetadataRequest,
        context: ExtensionContext,
    ) = MetadataResult(
        "9",
        title("Seriál"),
        episodes = mapOf((1 to 1) to title("Pilot"), (1 to 2) to title("Dva"), (1 to 3) to title("Tři"), (0 to 1) to title("Speciál")),
    )

    override fun seasons(
        providerId: String,
        context: ExtensionContext,
    ) = listOf(SeasonInfo(0, "Speciály", 1), SeasonInfo(1, "Řada 1", 3))
}

class IdentificationTest {
    private val dir = createTempDirectory("lumaframe-identify")
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
        dir.toFile().deleteRecursively() // only the test's own temporary folder
    }

    private fun sql(text: String) = db.dataSource.connection.use { c -> c.createStatement().use { it.execute(text) } }

    @Test
    fun manualAssignmentWinsSurvivesAndCanBeCleared() {
        db = TestDatabase.fresh()
        val setup = SetupStore(db.dataSource)
        val lib = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf("/media/filmy"))
        sql(
            "INSERT INTO item (library_id, kind, path, title, sort_title, year, metadata_from, seen_scan) VALUES " +
                "(${lib.id}, 'movie', '/a', 'Film', 'film', 2005, 'nfo', 1)",
        )
        sql("INSERT INTO external_id (item_id, provider, value) SELECT id, 'fake', '1' FROM item")
        val itemId =
            db.dataSource.connection.use { c ->
                c.createStatement().executeQuery("SELECT id FROM item").use {
                    it.next()
                    it.getLong(1)
                }
            }
        val registry = ExtensionRegistry(listOf(FakeFinder()), ExtensionStore(db.dataSource), SecretBox.openOrCreate(dir), "test")
        registry.update("fake", ExtensionChange(enabled = true))
        val store = ProviderMetadataStore(db.dataSource)
        val metadata = ProviderMetadata(registry, store, { setup.libraries() })
        metadata.runOnce()
        val manager = MediaManagerQueries(db.dataSource)
        assertEquals(1, manager.counts(lib.id)[MatchFilter.MISMATCH], "the NFO has year 2005, title 1 is from 1999")

        val identify = Identification(registry, store, RemoteImageStore(db.dataSource), metadata, { setup.libraries() })
        assertEquals(listOf("77"), identify.search(itemId, null, "Film", 2005)!!.map { it.providerId })
        assertEquals(true, identify.assign(itemId, "fake", "42"))
        val row = manager.items(lib.id, MatchFilter.MANUAL, null, 10, 0).single()
        assertEquals("42" to "Titul 42", row.providerId to row.matchedTitle, "a manual ID wins over the NFO ID")
        assertEquals(0, manager.counts(lib.id)[MatchFilter.MISMATCH])

        // A new load (scan, add-on change) keeps the manual assignment.
        store.markStale("fake")
        metadata.runOnce()
        assertEquals("42", manager.items(lib.id, MatchFilter.ALL, null, 10, 0).single().providerId)
        assertEquals(true, identify.reload(itemId), "bulk reload")
        assertEquals("42", manager.items(lib.id, MatchFilter.MANUAL, null, 10, 0).single().providerId, "the manual assignment stays")
        assertEquals(
            "Titul 42",
            CatalogQueries(db.dataSource)
                .detail(itemId)!!
                .fields["title"]
                ?.json
                ?.trim('"'),
        )

        assertEquals(true, identify.unassign(itemId))
        val back = manager.items(lib.id, MatchFilter.ALL, null, 10, 0).single()
        assertEquals("1" to false, back.providerId to back.manual, "after removal by the NFO again")
        assertEquals(false, identify.unassign(itemId))
        assertEquals(1, manager.items(lib.id, MatchFilter.ALL, "Titul 1", 10, 0).size, "search also in the matched title")
    }

    private fun episodeTitles(): Map<String, String?> =
        db.dataSource.connection.use { c ->
            c
                .createStatement()
                .executeQuery(
                    "SELECT e.path, m.fields ->> 'title' FROM item e " +
                        "LEFT JOIN item_provider_metadata m ON m.item_id = e.id WHERE e.kind = 'episode'",
                ).use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getString(2)) } }
        }

    @Test
    fun episodesVersionsSpecialsAndRange() {
        db = TestDatabase.fresh()
        val setup = SetupStore(db.dataSource)
        val lib = setup.createLibrary("Seriály", LibraryType.SHOWS, listOf("/media/serialy"))
        sql("INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) VALUES (${lib.id}, 'series', '/s', 'Seriál', 's', 1)")
        sql(
            "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, season_number, seen_scan) " +
                "SELECT ${lib.id}, id, 'season', '/s/1', 'Řada 1', '1', 1, 1 FROM item WHERE kind = 'series'",
        )
        sql(
            "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, season_number, episode_number, seen_scan) " +
                "SELECT ${lib.id}, s.id, 'episode', v.p, v.p, v.p, 1, v.e, 1 FROM item s, " +
                "(VALUES ('/s/1/e1.mkv', 1), ('/s/1/e1-4k.mkv', 1), ('/s/1/e2.mkv', 2), ('/s/1/e5.mkv', 5)) " +
                "AS v(p, e) WHERE s.kind = 'season'",
        )

        fun id(path: String) =
            db.dataSource.connection.use { c ->
                c.createStatement().executeQuery("SELECT id FROM item WHERE path = '$path'").use {
                    it.next()
                    it.getLong(1)
                }
            }
        val registry = ExtensionRegistry(listOf(FakeSeries()), ExtensionStore(db.dataSource), SecretBox.openOrCreate(dir), "test")
        registry.update("fake", ExtensionChange(enabled = true))
        val store = ProviderMetadataStore(db.dataSource)
        val metadata = ProviderMetadata(registry, store, { setup.libraries() })
        metadata.runOnce()
        assertEquals(
            mapOf("/s/1/e1.mkv" to "Pilot", "/s/1/e1-4k.mkv" to "Pilot", "/s/1/e2.mkv" to "Dva", "/s/1/e5.mkv" to null),
            episodeTitles(),
            "both versions of episode 1 get metadata",
        )
        val identify =
            Identification(
                registry,
                store,
                RemoteImageStore(db.dataSource),
                metadata,
                { setup.libraries() },
                {},
                EpisodeMappingStore(db.dataSource),
            )
        val series =
            db.dataSource.connection.use { c ->
                c.createStatement().executeQuery("SELECT id FROM item WHERE kind = 'series'").use {
                    it.next()
                    it.getLong(1)
                }
            }
        assertEquals(listOf(0, 1), identify.episodes(series)!!.seasons.map { it.number })

        assertEquals(true, identify.mapEpisode(id("/s/1/e5.mkv"), 0, 1, null))
        assertEquals(true, identify.mapEpisode(id("/s/1/e2.mkv"), 1, 2, 3))
        assertEquals("Speciál", episodeTitles()["/s/1/e5.mkv"])
        assertEquals("Dva / Tři", episodeTitles()["/s/1/e2.mkv"], "a file with two episodes")
        val special = CatalogQueries(db.dataSource).detail(id("/s/1/e5.mkv"))!!.summary
        assertEquals(0 to 1, special.season to special.episode, "displayed numbers by the assignment")
        assertEquals(listOf(0, 1), CatalogQueries(db.dataSource).detail(series)!!.children.map { it.season }, "episode under specials")

        assertEquals(true, identify.unmapEpisode(id("/s/1/e5.mkv")))
        assertEquals(null, episodeTitles()["/s/1/e5.mkv"], "after removal without old data")
        assertEquals(false, identify.unmapEpisode(id("/s/1/e5.mkv")))
        assertEquals(false, identify.mapEpisode(series, 1, 1, null), "a series is not an episode")
    }
}
