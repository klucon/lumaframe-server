/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.extensions.musicbrainz.CoverArtArchive
import cz.klucon.lumaframe.server.extensions.musicbrainz.ReleaseGroup
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.RemoteImageStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A provider that remembers the queries and finds nothing. */
private class Recorder : ImageProvider {
    val asked = mutableListOf<String>()
    var fail = false
    override val manifest =
        ExtensionManifest(
            "recorder",
            "Recorder",
            "1",
            "Test",
            null,
            emptyMap(),
            setOf(ExtensionPoint.IMAGES),
            setOf(LibraryType.MUSIC),
            listOf("example.org"),
        )

    override fun images(
        request: ImageRequest,
        context: ExtensionContext,
    ): List<RemoteImage> {
        asked += "${request.title}|${request.creator}"
        check(!fail) { "výpadek" }
        return emptyList()
    }
}

class RemoteImagesTest {
    private val dir = createTempDirectory("lumaframe-remote")
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
        dir.toFile().deleteRecursively() // only the test's own temporary folder
    }

    private fun sql(text: String) = db.dataSource.connection.use { c -> c.createStatement().use { it.execute(text) } }

    @Test
    fun onlyAlbumsWithoutImageAndEachOnce() {
        db = TestDatabase.fresh()
        val setup = SetupStore(db.dataSource)
        val lib = setup.createLibrary("Hudba", LibraryType.MUSIC, listOf("/media/hudba"))
        val movies = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf("/media/filmy"))
        sql(
            "INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) VALUES " +
                "(${lib.id}, 'album', '/a', 'Se složkou', 'a', 1), (${lib.id}, 'album', '/b', 'Bez obalu', 'b', 1), " +
                "(${lib.id}, 'album', '/c', 'Vložený', 'c', 1), (${lib.id}, 'album', '/d', 'Prázdný vložený', 'd', 1), " +
                "(${movies.id}, 'movie', '/m', 'Film', 'm', 1)",
        )
        sql(
            "INSERT INTO item_image (item_id, kind, path) SELECT id, 'poster', CASE title WHEN 'Se složkou' THEN '/a/cover.jpg' " +
                "WHEN 'Vložený' THEN 'embedded:/c/01.mp3' ELSE 'embedded:/d/01.mp3' END FROM item " +
                "WHERE title IN ('Se složkou', 'Vložený', 'Prázdný vložený')",
        )
        sql("INSERT INTO item_person (item_id, kind, ord, name) SELECT id, 'artist', 0, 'Kapela' FROM item WHERE title = 'Bez obalu'")
        val provider = Recorder()
        val registry = ExtensionRegistry(listOf(provider), ExtensionStore(db.dataSource), SecretBox.openOrCreate(dir), "test")
        registry.update("recorder", ExtensionChange(enabled = true))
        val images = RemoteImages(registry, RemoteImageStore(db.dataSource), { setup.libraries() }, { it == "embedded:/c/01.mp3" }, dir)
        assertEquals(0, images.runOnce())
        assertEquals(listOf("Bez obalu|Kapela", "Prázdný vložený|null"), provider.asked, "only albums without any cover")
        images.runOnce()
        assertEquals(2, provider.asked.size, "a failed search is not repeated for 30 days")
        // a provider error is not remembered as "not found"
        sql("DELETE FROM item_remote_image")
        provider.fail = true
        images.runOnce()
        provider.fail = false
        images.runOnce()
        assertEquals(5, provider.asked.size, "during an outage only one query per pass, then both albums again")
    }

    @Test
    fun musicBrainzPicksMatch() {
        val mb = CoverArtArchive()
        val body =
            """{"release-groups":[{"id":"a","title":"Bílé Vánoce","score":100,"first-release-date":"1993"},""" +
                """{"id":"b","title":"Bílé Vánoce","score":96,"first-release-date":"1982-11"},{"id":"c","title":"Jiné","score":60}]}"""
        val groups = mb.parse(body)
        assertEquals(listOf(ReleaseGroup("a", "Bílé Vánoce", 100, 1993), ReleaseGroup("b", "Bílé Vánoce", 96, 1982)), groups.take(2))
        assertEquals(listOf("b", "a"), mb.choose(groups, 1982, 90).map { it.id }, "an album from the same year first")
        assertEquals(listOf("a", "b"), mb.choose(groups, null, 90).map { it.id })
        assertEquals(emptyList(), mb.choose(groups, null, 101))
    }

    @Test
    fun tmdbPicksImagesByLanguage() {
        val tmdb = cz.klucon.lumaframe.server.extensions.tmdb.TmdbImages
        val root =
            kotlinx.serialization.json.Json
                .parseToJsonElement(
                    """{"posters":[{"file_path":"/en.jpg","iso_639_1":"en","vote_average":8},""" +
                        """{"file_path":"/cs.jpg","iso_639_1":"cs","vote_average":5},""" +
                        """{"file_path":"/cs2.jpg","iso_639_1":"cs","vote_average":6}],""" +
                        """"backdrops":[{"file_path":"/b-en.jpg","iso_639_1":"en","vote_average":9},""" +
                        """{"file_path":"/b.jpg","iso_639_1":null,"vote_average":4}],"logos":[]}""",
                ).let { it as kotlinx.serialization.json.JsonObject }
        assertEquals("/cs2.jpg", tmdb.best(tmdb.list(root, "posters"), listOf("cs", "en", null))?.path, "Czech, best rated")
        assertEquals("/b.jpg", tmdb.best(tmdb.list(root, "backdrops"), listOf(null, "cs", "en"))?.path, "background without text")
        assertEquals(null, tmdb.best(tmdb.list(root, "logos"), listOf("cs", "en", null)))
    }
}
