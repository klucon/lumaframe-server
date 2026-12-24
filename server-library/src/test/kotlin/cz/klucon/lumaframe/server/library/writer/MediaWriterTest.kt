/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library.writer

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.storage.CatalogQueries
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.OverrideStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import cz.klucon.lumaframe.server.storage.WritePlanStore
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaWriterTest {
    private val dir = createTempDirectory("lumaframe-writer")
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
                st.executeQuery().use {
                    it.next()
                    it.getLong(1)
                }
            }
        }

    private class Fixture(
        val library: Long,
        val movie: Path,
        val nfo: Path,
        val series: Path,
    )

    private fun fixture(): Fixture {
        db = TestDatabase.fresh()
        val media = Files.createDirectories(dir.resolve("filmy"))
        val movie = Files.createDirectories(media.resolve("Film (2000)"))
        val video = movie.resolve("Film (2000) - 1080p.mkv").also { it.writeText("video") }
        val nfo =
            movie.resolve("Film (2000) - 1080p.nfo").also {
                it.writeText(
                    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<movie>\n  <title>Film</title>\n  <year>2000</year>\n" +
                        "  <fileinfo><streamdetails><video><codec>hevc</codec></video></streamdetails></fileinfo>\n</movie>\n" +
                        "https://www.themoviedb.org/movie/1",
                )
            }
        val series = Files.createDirectories(media.resolve("Seriál"))
        val cache = dir.resolve("cache.jpg").also { it.writeText("obrázek") }
        val lib = SetupStore(db.dataSource).createLibrary("Filmy", LibraryType.MIXED, listOf(media.toString()))
        sql(
            "INSERT INTO item (library_id, kind, path, title, sort_title, year, metadata_from, seen_scan) VALUES " +
                "(${lib.id}, 'movie', '$movie', 'Film', 'film', 2000, 'nfo', 1), " +
                "(${lib.id}, 'series', '$series', 'Seriál', 'serial', NULL, 'filename', 1)",
        )
        sql("INSERT INTO media_file (item_id, path, size_bytes, modified_at) SELECT id, '$video', 5, now() FROM item WHERE title = 'Film'")
        sql(
            "INSERT INTO item_provider_metadata (item_id, provider, provider_id, language, fields) " +
                "SELECT id, 'tmdb', '42', 'cs', '{\"tagline\": \"Slogan z TMDB\", \"plot\": \"Popis seriálu\"}' FROM item",
        )
        sql(
            "INSERT INTO item_remote_image (item_id, kind, provider, path) " +
                "SELECT id, 'poster', 'tmdb', '$cache' FROM item WHERE title = 'Film'",
        )
        OverrideStore(db.dataSource).set(id("Film"), mapOf("title" to "\"Můj film\""))
        return Fixture(lib.id, movie, nfo, series)
    }

    @Test
    fun planApplyBackupAndRevert() {
        val fx = fixture()
        val movie = fx.movie
        val nfo = fx.nfo
        val series = fx.series
        val store = WritePlanStore(db.dataSource)
        val writer = MediaWriter(CatalogQueries(db.dataSource), store, dir.resolve("zalohy"))

        val planId = writer.plan(fx.library, WriteOptions())
        val ops = store.ops(planId)
        assertEquals(
            listOf("nfo:update:${nfo.fileName}", "image:create:Film (2000) - 1080p-poster.jpg", "nfo:create:tvshow.nfo"),
            ops.map { "${it.kind}:${it.action}:${Path.of(it.path).fileName}" },
        )
        assertTrue(
            ops
                .first()
                .changes!!
                .split(',')
                .containsAll(listOf("title", "tagline", "ids")),
            "changed fields: ${ops.first().changes}",
        )
        val (before, after) = writer.preview(planId, 1)!!
        assertTrue(before!!.contains("<title>Film</title>") && after!!.contains("<title>Můj film</title>"))

        writer.apply(planId)!!
        val written = nfo.readText()
        assertTrue(written.contains("<title>Můj film</title>") && written.contains("<tagline>Slogan z TMDB</tagline>"))
        assertTrue(written.contains("<codec>hevc</codec>"), "the content from tinyMediaManager stayed")
        assertTrue(written.contains("""<uniqueid default="true" type="tmdb">42</uniqueid>""") || written.contains("""type="tmdb""""))
        assertEquals("obrázek", movie.resolve("Film (2000) - 1080p-poster.jpg").readText())
        assertTrue(series.resolve("tvshow.nfo").readText().contains("<plot>Popis seriálu</plot>"))
        assertTrue(Files.list(dir.resolve("zalohy/plan-$planId")).use { it.count() } == 1L, "backup of the overwritten NFO")

        assertTrue(store.ops(writer.plan(fx.library, WriteOptions())).isEmpty(), "nothing left to change after writing")
        assertNull(writer.apply(planId), "an applied plan cannot be applied again")

        // tvshow.nfo was changed by someone else in the meantime – undo must not delete it
        series.resolve("tvshow.nfo").writeText("<tvshow><title>ruční</title></tvshow>")
        writer.undo(planId)!!
        assertTrue(nfo.readText().contains("<title>Film</title>") && !nfo.readText().contains("Můj film"), "NFO restored from the backup")
        assertFalse(movie.resolve("Film (2000) - 1080p-poster.jpg").exists(), "created image deleted")
        assertEquals("<tvshow><title>ruční</title></tvshow>", series.resolve("tvshow.nfo").readText(), "a foreign change stayed")
        assertEquals("The file changed since writing – not restored", store.ops(planId).last().message)
    }

    @Test
    fun nfoAndImageProposalsPerTitle() {
        // Media check prepares proposals per title; a rejected one is not offered again, accepting only the selected title
        val fx = fixture()
        val store = WritePlanStore(db.dataSource)
        val proposals =
            cz.klucon.lumaframe.server.storage
                .ProposalStore(db.dataSource)
        val writer = MediaWriter(CatalogQueries(db.dataSource), store, dir.resolve("zalohy"))
        val auto = WriteProposals(writer, store, proposals, dir.resolve("zalohy"))
        assertEquals(2, auto.check(fx.library), "movie (NFO + poster) and series (tvshow.nfo)")
        val film = id("Film")
        val serial = id("Seriál")
        val plan = proposals.writeOps(fx.library, listOf("planned")).first().planId
        auto.reject(plan, setOf(serial))
        assertEquals(1, auto.check(fx.library), "a rejected series with the same proposal is not offered")
        val open = proposals.writeOps(fx.library, listOf("planned"))
        assertEquals(setOf(film), open.map { it.rootId }.toSet())
        assertEquals(1, auto.apply(open.first().planId, setOf(film), "poster"), "only the poster – the movie NFO stays in the proposals")
        assertEquals(listOf("nfo"), proposals.writeOps(fx.library, listOf("planned")).map { it.kind })
        assertEquals(1, auto.apply(open.first().planId, setOf(film), "nfo"))
        assertEquals("obrázek", fx.movie.resolve("Film (2000) - 1080p-poster.jpg").readText())
        assertFalse(fx.series.resolve("tvshow.nfo").exists(), "the series was not written")
        assertEquals(2, auto.undo(open.first().planId, setOf(film)))
        assertFalse(fx.movie.resolve("Film (2000) - 1080p-poster.jpg").exists())
    }
}

class NfoMergeTest {
    @Test
    fun originCommentBelongsToLumaframe() {
        val nfo =
            "<?xml version=\"1.0\"?>\n<!--created on 2026-11-08 16:57:28 by tinyMediaManager 5.3.5 for JELLYFIN-->\n" +
                "<movie><title>A</title></movie>"
        val out = NfoMerge.merge(nfo, "movie", NfoValues(title = "B"))!!.text
        assertFalse(out.contains("tinyMediaManager"), out)
        assertTrue(Regex("<!--updated on .+ by Lumaframe Server-->").containsMatchIn(out), out)
        assertTrue(NfoMerge.merge(null, "movie", NfoValues(title = "B"))!!.text.contains("by Lumaframe Server-->"))
    }

    @Test
    fun defaultFalseDoesNotChange() {
        val nfo =
            "<movie><title>A</title><uniqueid default=\"false\" type=\"tmdb\">42</uniqueid>" +
                "<uniqueid default=\"true\" type=\"imdb\">tt1</uniqueid></movie>"
        assertNull(NfoMerge.merge(nfo, "movie", NfoValues(title = "A", ids = mapOf("tmdb" to "42", "imdb" to "tt1"))), "nothing changes")
    }

    @Test
    fun titleIdDefaultAndCollectionInAllWays() {
        // NFO after the first write: tmdbset by mistake as the default, the title ID only in the older notation
        val nfo =
            "<movie><title>A</title><tmdbid>42</tmdbid><id>tt0001</id><set><name>Kolekce</name></set>" +
                "<uniqueid default=\"true\" type=\"tmdbset\">7</uniqueid></movie>"
        val out =
            NfoMerge.merge(
                nfo,
                "movie",
                NfoValues(ids = mapOf("tmdb" to "42", "imdb" to "tt0001", "tmdbset" to "7"), collectionId = "7"),
            )!!
        assertTrue(out.text.contains("""<uniqueid default="true" type="tmdb">42</uniqueid>"""), out.text)
        assertTrue(out.text.contains("""<uniqueid default="false" type="tmdbset">7</uniqueid>"""), "the collection is not the default")
        assertTrue(out.text.contains("""<uniqueid type="imdb">tt0001</uniqueid>"""))
        assertTrue(out.text.contains("""<set tmdbcolid="7">""") && out.text.contains("<collectionnumber>7</collectionnumber>"), out.text)
        assertNull(
            NfoMerge.merge(out.text, "movie", NfoValues(ids = mapOf("tmdb" to "42", "tmdbset" to "7"), collectionId = "7")),
            "no changes the second time",
        )
    }
}
