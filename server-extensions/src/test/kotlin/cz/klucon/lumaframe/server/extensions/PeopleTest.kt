/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.CatalogQueries
import cz.klucon.lumaframe.server.storage.CreditRow
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.FilmographyEntry
import cz.klucon.lumaframe.server.storage.FilmographyStore
import cz.klucon.lumaframe.server.storage.PersonDetails
import cz.klucon.lumaframe.server.storage.PersonStore
import cz.klucon.lumaframe.server.storage.ProviderMetadataStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDate
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A provider with a cast: the same actor (id 7) plays in a movie and as a guest in an episode. */
private class FakePeople : MetadataProvider {
    // Person details are loaded concurrently (several threads) – the list must be thread-safe.
    val persons: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    override val manifest =
        ExtensionManifest(
            "fake-people",
            "Fake",
            "1",
            "Test",
            null,
            emptyMap(),
            setOf(ExtensionPoint.METADATA),
            setOf(LibraryType.MOVIES, LibraryType.SHOWS),
            listOf("example.org"),
        )

    override fun peopleEnabled(context: ExtensionContext) = true

    override fun metadata(
        request: MetadataRequest,
        context: ExtensionContext,
    ): MetadataResult {
        val actor = CreditRow("7", "Josef Abrhám", "actor", "Pan Tau")
        val director = CreditRow("9", "Režisér", "crew", department = "Directing", job = "Director")
        return if (request.kind == "movie") {
            MetadataResult("1", mapOf("title" to JsonPrimitive(request.title)), credits = listOf(actor, director))
        } else {
            MetadataResult(
                "2",
                emptyMap(),
                credits = listOf(CreditRow("8", "Stálý herec", "actor", "Hlavní role")),
                episodeCredits = mapOf((1 to 1) to listOf(actor.copy(kind = "guest", character = "Host"))),
            )
        }
    }

    override fun person(
        providerId: String,
        context: ExtensionContext,
    ): PersonDetails? {
        persons += providerId
        return if (providerId == "9") {
            null
        } else {
            PersonDetails("Josef Abrhám", LocalDate.of(1939, 8, 14), LocalDate.of(2022, 4, 30), "Praha", "Herec.", "Acting", 2, null)
        }
    }
}

class PeopleTest {
    private val dir = createTempDirectory("lumaframe-people")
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
    fun centralPeopleGuestsAndNfoWins() {
        db = TestDatabase.fresh()
        val setup = SetupStore(db.dataSource)
        val movies = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf("/media/filmy"))
        val shows = setup.createLibrary("Seriály", LibraryType.SHOWS, listOf("/media/serialy"))
        sql(
            "INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) VALUES " +
                "(${movies.id}, 'movie', '/a', 'Film bez NFO', 'a', 1), (${movies.id}, 'movie', '/b', 'Film s NFO', 'b', 1), " +
                "(${shows.id}, 'series', '/s', 'Seriál', 's', 1)",
        )
        sql(
            "INSERT INTO item_person (item_id, kind, ord, name, role) " +
                "SELECT id, 'actor', 0, 'Jiný herec', 'Z NFO' FROM item WHERE title = 'Film s NFO' " +
                "UNION ALL SELECT id, 'actor', 1, 'josef abrhám', NULL FROM item WHERE title = 'Film s NFO'",
        )
        val series = id("Seriál")
        sql(
            "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, season_number, seen_scan) " +
                "VALUES (${shows.id}, $series, 'season', '/s/1', 'Řada 1', '1', 1, 1)",
        )
        sql(
            "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, season_number, episode_number, seen_scan) " +
                "VALUES (${shows.id}, ${id("Řada 1")}, 'episode', '/s/1/1', 'S01E01', '1', 1, 1, 1)",
        )
        val provider = FakePeople()
        val registry = ExtensionRegistry(listOf(provider), ExtensionStore(db.dataSource), SecretBox.openOrCreate(dir), "test")
        registry.update("fake-people", ExtensionChange(enabled = true))
        val people = PersonStore(db.dataSource)
        ProviderMetadata(registry, ProviderMetadataStore(db.dataSource), { setup.libraries() }, people).runOnce()
        val catalog = CatalogQueries(db.dataSource)

        val a = catalog.detail(id("Film bez NFO"))!!.people
        assertEquals(listOf("actor:Josef Abrhám:Pan Tau", "crew:Režisér:Director"), a.map { "${it.kind}:${it.name}:${it.role ?: it.job}" })
        val josef = a.first().personId!!

        val b = catalog.detail(id("Film s NFO"))!!.people
        assertEquals(listOf("Jiný herec", "josef abrhám"), b.filter { it.kind == "actor" }.map { it.name }, "actors from the NFO stay")
        assertEquals(josef, b[1].personId, "and get a central person by name")
        assertEquals("Pan Tau", b[1].role, "missing role from the add-on")
        assertNull(b[0].personId)

        val episode = catalog.detail(id("S01E01"))!!.people
        assertEquals(listOf("guest:Josef Abrhám"), episode.map { "${it.kind}:${it.name}" })
        assertEquals(josef, episode.single().personId, "one person in a movie and an episode")

        val credits = people.credits(josef, setOf(movies.id, shows.id))
        assertEquals(3, credits.size, "two movies and a series episode")
        assertEquals(1, credits.single { it.titleId == series }.episodes, "an episode counts under the series")
        assertEquals(emptyList(), people.credits(josef, setOf(999)), "only visible libraries")

        // Person details in advance: each person once, an unknown one is not tried again.
        val details = PeopleDetails(registry, people, dir)
        assertEquals(3, details.runOnce())
        assertEquals(0, details.runOnce())
        assertEquals(listOf("7", "8", "9"), provider.persons.sorted())
        val p = people.person(josef)!!
        assertEquals(LocalDate.of(1939, 8, 14), p.birthday)
        assertEquals("Praha", p.birthplace)

        filmography(josef, movies.id, shows.id)

        search(josef, movies.id, shows.id)
    }

    private fun filmography(
        josef: Long,
        movies: Long,
        shows: Long,
    ) {
        // Filmography: a movie from the library is linked through the add-on metadata (TMDB ID), the others stay outside the library.
        val films = FilmographyStore(db.dataSource)
        val entries =
            listOf(
                FilmographyEntry("movie", "1", "Film bez NFO", 2000, "cast", "Pan Tau", null, null),
                FilmographyEntry("movie", "555", "Jiný film", 1970, "cast", "Host", null, null),
                FilmographyEntry("tv", "1", "Seriál se stejným ID", 1980, "cast", null, null, 3),
            )
        films.save(josef, "cs", entries)
        val stored = films.get(josef)!!
        assertEquals(entries, stored.entries)
        assertEquals(true, stored.fresh("cs", java.time.Duration.ofDays(7)))
        assertEquals(false, stored.fresh("en", java.time.Duration.ofDays(7)), "another language = reload")
        val owned = films.inLibrary(entries, setOf(movies, shows), "fake-people")
        assertEquals(mapOf(("movie" to "1") to id("Film bez NFO")), owned, "a movie and a series have separate IDs")
        assertEquals(emptyMap(), films.inLibrary(entries, setOf(shows), "fake-people"), "only visible libraries")
    }

    private fun search(
        josef: Long,
        movies: Long,
        shows: Long,
    ) {
        // Search: a central person with a link to the person page, a name only from the NFO stays without an ID.
        val hits =
            cz.klucon.lumaframe.server.storage
                .SearchQueries(db.dataSource)
                .search(setOf(movies, shows), "abrham", 10)
                .people
        assertEquals(listOf("Josef Abrhám" to josef), hits.map { it.name to it.personId }, "the same name from the NFO is not duplicated")
        assertEquals(3, hits.single().count, "two movies and a series")
        val nfoOnly =
            cz.klucon.lumaframe.server.storage
                .SearchQueries(db.dataSource)
                .search(setOf(movies), "jiný", 10)
                .people
        assertEquals(listOf("Jiný herec" to null), nfoOnly.map { it.name to it.personId })
    }
}
