/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.CatalogQueries
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.ItemSort
import cz.klucon.lumaframe.server.storage.ProviderMetadataStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Metadata provider: "finds" every title (except "Neznámý"), returns season 1 with two episodes for a series. */
private class FakeMetadata : MetadataProvider {
    val asked = mutableListOf<String>()
    var fail = false
    override val manifest =
        ExtensionManifest(
            "fake-meta",
            "Fake",
            "1",
            "Test",
            null,
            emptyMap(),
            setOf(ExtensionPoint.METADATA),
            setOf(LibraryType.MOVIES, LibraryType.SHOWS),
            listOf("example.org"),
            listOf(SettingSpec("overwrite", SettingType.CHOICE, default = "missing", choices = listOf("missing", "nfo"))),
        )

    override fun overrideNfo(context: ExtensionContext) = context.setting("overwrite") == "nfo"

    override fun metadata(
        request: MetadataRequest,
        context: ExtensionContext,
    ): MetadataResult? {
        asked += "${request.title}|${context.language}|${request.seasons}"
        check(!fail) { "výpadek" }
        if (request.title == "Neznámý") return null
        val fields =
            mapOf(
                "title" to JsonPrimitive("${request.title} (TMDB)"),
                "plot" to JsonPrimitive("Popis z doplňku"),
                "year" to JsonPrimitive(1966),
                "rating" to JsonPrimitive(7.9),
                "genres" to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("Drama"))),
                "genreKeys" to JsonObject(mapOf("drama" to JsonPrimitive("Drama"))),
            )
        val episodes =
            mapOf(
                (1 to 1) to mapOf("title" to JsonPrimitive("Pilot"), "plot" to JsonPrimitive("První díl")),
                (1 to 2) to mapOf("title" to JsonPrimitive("Druhý")),
            )
        return MetadataResult("42", fields, mapOf(1 to mapOf("plot" to JsonPrimitive("Řada 1"))), episodes)
    }
}

class ProviderMetadataTest {
    private val dir = createTempDirectory("lumaframe-meta")
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
        dir.toFile().deleteRecursively() // only the test's own temporary folder
    }

    private fun sql(text: String) = db.dataSource.connection.use { c -> c.createStatement().use { it.execute(text) } }

    private fun id(title: String): Long =
        db.dataSource.connection.use { c ->
            c.prepareStatement("SELECT id FROM item WHERE title = ?").use { st ->
                st.setString(1, title)
                st.executeQuery().use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
        }

    @Test
    fun addonMetadataNfoAndLockTakePrecedence() {
        db = TestDatabase.fresh()
        val setup = SetupStore(db.dataSource)
        val lib = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf("/media/filmy"))
        sql(
            "INSERT INTO item (library_id, kind, path, title, sort_title, year, plot, metadata_from, seen_scan) VALUES " +
                "(${lib.id}, 'movie', '/a', 'Vlaky', 'vlaky', NULL, NULL, 'filename', 1), " +
                "(${lib.id}, 'movie', '/b', 'S NFO', 's nfo', 2000, 'Popis z NFO', 'nfo', 1), " +
                "(${lib.id}, 'movie', '/c', 'Zamčený', 'zamceny', NULL, NULL, 'filename', 1), " +
                "(${lib.id}, 'movie', '/d', 'Neznámý', 'neznamy', NULL, NULL, 'filename', 1)",
        )
        sql(
            "INSERT INTO item_field (item_id, field, value, source) " +
                "SELECT id, 'plot', '\"Popis z NFO\"', 'nfo' FROM item WHERE title = 'S NFO'",
        )
        sql("INSERT INTO item_genre (item_id, genre, label) SELECT id, 'comedy', 'Komedie' FROM item WHERE title = 'S NFO'")
        sql(
            "INSERT INTO item_field (item_id, field, value, source, locked) " +
                "SELECT id, 'title', '\"Zamčený\"', 'user', TRUE FROM item WHERE title = 'Zamčený'",
        )
        val provider = FakeMetadata()
        val store = ProviderMetadataStore(db.dataSource)
        val registry =
            ExtensionRegistry(listOf(provider), ExtensionStore(db.dataSource), SecretBox.openOrCreate(dir), "test") { "cs" to "CZ" }
        registry.update("fake-meta", ExtensionChange(enabled = true))
        val metadata = ProviderMetadata(registry, store, { setup.libraries() })
        assertEquals(3, metadata.runOnce(), "three found, not the unknown one")
        val catalog = CatalogQueries(db.dataSource)

        val a = catalog.detail(id("Vlaky"))!!
        assertEquals("Vlaky (TMDB)", a.summary.title, "title without an NFO from the add-on")
        assertEquals(1966, a.summary.year)
        assertEquals("Popis z doplňku", a.plot)
        assertEquals(mapOf("drama" to "Drama"), a.genres)
        assertEquals("provider", a.fields["rating"]?.source)

        val b = catalog.detail(id("S NFO"))!!
        assertEquals("S NFO", b.summary.title, "the NFO wins")
        assertEquals(2000, b.summary.year)
        assertEquals("Popis z NFO", b.plot)
        assertEquals(mapOf("comedy" to "Komedie"), b.genres)
        assertEquals("7.9", b.fields["rating"]?.json, "fills in a missing field")

        assertEquals("Zamčený", catalog.detail(id("Zamčený"))!!.summary.title, "a locked title is not overwritten")

        val drama = catalog.page(lib.id, null, ItemSort.TITLE, null, 10, genre = "drama").items.map { it.title }
        assertEquals(listOf("Vlaky (TMDB)", "Zamčený"), drama, "genre filter from the add-on (not for an item with NFO genres)")
        assertEquals(listOf("drama" to 2, "comedy" to 1), catalog.genres(lib.id).map { it.key to it.count })

        metadata.runOnce()
        assertEquals(4, provider.asked.size, "neither found nor not-found are retried right away")

        // "Also NFO data": after the setting changes it reloads and the add-on overwrites the NFO, but not a locked field.
        registry.update("fake-meta", ExtensionChange(settings = mapOf("overwrite" to "nfo")))
        store.markStale("fake-meta")
        metadata.runOnce()
        val b2 = catalog.detail(id("S NFO"))!!
        assertEquals("S NFO (TMDB)", b2.summary.title)
        assertEquals("Popis z doplňku", b2.plot)
        assertEquals(mapOf("drama" to "Drama"), b2.genres)
        assertEquals("Zamčený", catalog.detail(id("Zamčený"))!!.summary.title)
    }

    @Test
    fun allItemsInOnePass() {
        db = TestDatabase.fresh()
        val setup = SetupStore(db.dataSource)
        val lib = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf("/media/filmy"))
        sql(
            "INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) " +
                "SELECT ${lib.id}, 'movie', '/m' || n, 'Film ' || n, 'f' || n, 1 FROM generate_series(1, 450) n",
        )
        val provider = FakeMetadata()
        val registry = ExtensionRegistry(listOf(provider), ExtensionStore(db.dataSource), SecretBox.openOrCreate(dir), "test")
        registry.update("fake-meta", ExtensionChange(enabled = true))
        val metadata = ProviderMetadata(registry, ProviderMetadataStore(db.dataSource), { setup.libraries() })
        assertEquals(450, metadata.runOnce(), "more than one batch in one pass")
        assertEquals(450, provider.asked.size)
    }

    @Test
    fun seriesEpisodesAndOutageIsNotRemembered() {
        db = TestDatabase.fresh()
        val setup = SetupStore(db.dataSource)
        val lib = setup.createLibrary("Seriály", LibraryType.SHOWS, listOf("/media/serialy"))
        sql("INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) VALUES (${lib.id}, 'series', '/s', 'Seriál', 's', 1)")
        val series = id("Seriál")
        sql(
            "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, season_number, seen_scan) " +
                "VALUES (${lib.id}, $series, 'season', '/s/1', 'Řada 1', '1', 1, 1)",
        )
        val season = id("Řada 1")
        sql(
            "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, season_number, episode_number, seen_scan) VALUES " +
                "(${lib.id}, $season, 'episode', '/s/1/e1', 'S01E01', '1', 1, 1, 1), " +
                "(${lib.id}, $season, 'episode', '/s/1/e2', 'S01E02', '2', 1, 2, 1)",
        )
        val provider = FakeMetadata().apply { fail = true }
        val registry =
            ExtensionRegistry(listOf(provider), ExtensionStore(db.dataSource), SecretBox.openOrCreate(dir), "test") { "en" to "US" }
        registry.update("fake-meta", ExtensionChange(enabled = true))
        val metadata = ProviderMetadata(registry, ProviderMetadataStore(db.dataSource), { setup.libraries() })
        assertEquals(0, metadata.runOnce())
        provider.fail = false
        assertEquals(1, metadata.runOnce(), "an outage is not remembered as not found")
        assertEquals("Seriál|en|[1]", provider.asked.last(), "library language and season numbers")
        val catalog = CatalogQueries(db.dataSource)
        assertEquals(listOf("Pilot", "Druhý"), catalog.detail(season)!!.children.map { it.title })
        assertEquals("Řada 1", catalog.detail(season)!!.plot)
        assertEquals("První díl", catalog.detail(id("S01E01"))!!.plot)
    }
}
