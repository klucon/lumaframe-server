/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.lyrics

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.extensions.ExtensionChange
import cz.klucon.lumaframe.server.extensions.ExtensionContext
import cz.klucon.lumaframe.server.extensions.ExtensionManifest
import cz.klucon.lumaframe.server.extensions.ExtensionPoint
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.LyricsProvider
import cz.klucon.lumaframe.server.extensions.LyricsRequest
import cz.klucon.lumaframe.server.extensions.LyricsResult
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.LyricsStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private class FakeLyrics : LyricsProvider {
    val asked = mutableListOf<LyricsRequest>()
    var fail = false
    override val manifest =
        ExtensionManifest(
            "fake-lyrics",
            "Fake",
            "1",
            "Test",
            null,
            emptyMap(),
            setOf(ExtensionPoint.LYRICS),
            setOf(LibraryType.MUSIC),
            listOf("a.org"),
        )

    override fun lyrics(
        request: LyricsRequest,
        context: ExtensionContext,
    ): LyricsResult? {
        asked += request
        if (fail) error("výpadek")
        return if (request.title == "Známá") LyricsResult("[00:01.00]Ahoj\n[00:02.00]Světe", true) else null
    }
}

class TrackLyricsTest {
    private val dir = createTempDirectory("lumaframe-lyrics")
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
        dir.toFile().deleteRecursively() // only the test's own temporary folder
    }

    private fun sql(text: String) = db.dataSource.connection.use { c -> c.createStatement().use { it.execute(text) } }

    private fun id(text: String): Long =
        db.dataSource.connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery(text).use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
        }

    @Test
    fun localFileTagsAndAddonWithCache() {
        db = TestDatabase.fresh()
        val music = SetupStore(db.dataSource).createLibrary("Hudba", LibraryType.MUSIC, listOf(dir.toString()))
        sql(
            "INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) " +
                "VALUES (${music.id}, 'artist', '$dir/a', 'Jana', 'j', 1)",
        )
        val artist = id("SELECT id FROM item WHERE kind = 'artist'")
        sql(
            "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, seen_scan) " +
                "VALUES (${music.id}, $artist, 'album', '$dir/a/b', 'Jaro', 'j', 1)",
        )
        val album = id("SELECT id FROM item WHERE kind = 'album'")
        val files =
            listOf("Místní", "Známá", "Neznámá").map { title ->
                val path = dir.resolve("$title.mp3").also { Files.writeString(it, "x") }
                sql(
                    "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, seen_scan) " +
                        "VALUES (${music.id}, $album, 'track', '$path', '$title', '$title', 1)",
                )
                val item = id("SELECT id FROM item WHERE title = '$title'")
                sql(
                    "INSERT INTO media_file (item_id, path, size_bytes, modified_at, media_info) " +
                        "VALUES ($item, '$path', 1, now(), '{\"durationMs\": 185400}')",
                )
                id("SELECT id FROM media_file WHERE item_id = $item")
            }
        Files.writeString(dir.resolve("Místní.lrc"), "[00:03.00]Z místního souboru")
        val fake = FakeLyrics()
        val registry = ExtensionRegistry(listOf(fake), ExtensionStore(db.dataSource), SecretBox.openOrCreate(dir), "test")
        val lyrics = TrackLyrics(registry, LyricsStore(db.dataSource), null)

        fun of(file: Long) = lyrics.track(file)?.let(lyrics::lyrics)

        val local = of(files[0])!!
        assertEquals("lrc" to listOf(3000L), local.source to local.lines.map { it.timeMs })
        assertNull(of(files[1]), "a disabled add-on is not asked")
        assertEquals(emptyList(), fake.asked)

        registry.update("fake-lyrics", ExtensionChange(enabled = true))
        fake.fail = true
        assertNull(of(files[1]), "outage")
        fake.fail = false
        val remote = of(files[1])!!
        assertEquals("fake-lyrics" to "Ahoj\nSvěte", remote.source to remote.text)
        assertEquals(LyricsRequest("Jana", "Známá", "Jaro", 185), fake.asked.last(), "artist from the album, album and duration")
        assertNull(of(files[2]))
        val asked = fake.asked.size
        assertEquals("Ahoj\nSvěte", of(files[1])!!.text, "stored lyrics")
        assertNull(of(files[2]), "stored not found")
        assertEquals(asked, fake.asked.size, "the add-on is not asked a second time")
        assertEquals(listOf(), fake.asked.filter { it.title == "Místní" }, "a local file wins")
    }
}
