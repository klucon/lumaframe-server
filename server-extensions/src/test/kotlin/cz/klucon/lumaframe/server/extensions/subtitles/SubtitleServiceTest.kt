/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.subtitles

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.extensions.ExtensionChange
import cz.klucon.lumaframe.server.extensions.ExtensionContext
import cz.klucon.lumaframe.server.extensions.ExtensionManifest
import cz.klucon.lumaframe.server.extensions.ExtensionPoint
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.SubtitleFile
import cz.klucon.lumaframe.server.extensions.SubtitleHit
import cz.klucon.lumaframe.server.extensions.SubtitleProvider
import cz.klucon.lumaframe.server.extensions.SubtitleRequest
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.SubtitleStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A test subtitle provider: remembers the last query, offers one set of Czech subtitles. */
private class FakeSubtitles : SubtitleProvider {
    var last: SubtitleRequest? = null

    override val manifest =
        ExtensionManifest(
            "fakesubs",
            "Fake",
            "1",
            "Test",
            null,
            emptyMap(),
            setOf(ExtensionPoint.SUBTITLES),
            setOf(LibraryType.SHOWS),
            listOf("example.org"),
        )

    override fun subtitles(
        request: SubtitleRequest,
        context: ExtensionContext,
    ): List<SubtitleHit> {
        last = request
        return listOf(SubtitleHit("7", "cs", "Release", 3, true, false, false))
    }

    override fun download(
        id: String,
        context: ExtensionContext,
    ) = SubtitleFile("1\n00:00:01,000 --> 00:00:02,000\nAhoj\n".toByteArray(), "srt")
}

/** Subtitles from an add-on: an episode query by series, written next to the video, no overwriting, removing only unchanged ones. */
class SubtitleServiceTest {
    private val dir = createTempDirectory("lumaframe-subs")
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
        dir.toFile().deleteRecursively() // only the test's own temporary folder
    }

    private fun id(sql: String): Long =
        db.dataSource.connection.use { c -> c.createStatement().executeQuery(sql).use { rs -> rs.next().let { rs.getLong(1) } } }

    @Test
    fun searchDownloadAndRemoval() {
        db = TestDatabase.fresh()
        val root = Files.createDirectories(dir.resolve("serialy"))
        val video = Files.createDirectories(root.resolve("Seriál (2020)/Season 01")).resolve("Seriál - S01E02.mkv")
        Files.write(video, ByteArray(200_000))
        Files.setPosixFilePermissions(
            video,
            java.nio.file.attribute.PosixFilePermissions
                .fromString("rw-r--r--"),
        )
        val setup = SetupStore(db.dataSource)
        val lib = setup.createLibrary("Seriály", LibraryType.SHOWS, listOf(root.toString())).id
        val insert =
            "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, year, season_number, episode_number, seen_scan) " +
                "VALUES"
        val series =
            id("$insert ($lib, NULL, 'series', '${root.resolve("Seriál (2020)")}', 'Seriál', 'serial', 2020, NULL, NULL, 1) RETURNING id")
        val season = id("$insert ($lib, $series, 'season', '${video.parent}', 'Řada 1', 'rada 1', NULL, 1, NULL, 1) RETURNING id")
        val episode = id("$insert ($lib, $season, 'episode', '$video', 'Díl', 'dil', NULL, 1, 2, 1) RETURNING id")
        id("INSERT INTO external_id (item_id, provider, value) VALUES ($series, 'tmdb', '99') RETURNING item_id")
        val file =
            id("INSERT INTO media_file (item_id, path, size_bytes, modified_at) VALUES ($episode, '$video', 200000, now()) RETURNING id")

        val fake = FakeSubtitles()
        val registry =
            ExtensionRegistry(listOf(fake), ExtensionStore(db.dataSource), SecretBox.openOrCreate(dir), "test")
        registry.update("fakesubs", ExtensionChange(enabled = true))
        val service = SubtitleService(registry, SubtitleStore(db.dataSource), { setup.libraries() })

        val found = service.search(file, listOf("cs", "x y"))!!
        assertEquals(listOf("7"), found.hits.map { it.second.id })
        val request = fake.last!!
        val asked = listOf(request.kind, request.title, request.ids["tmdb"], "${request.season}", "${request.episode}")
        assertEquals(listOf("episode", "Seriál", "99", "1", "2"), asked, "an episode is searched by the series")
        assertEquals(listOf("cs"), request.languages, "an invalid language is dropped")
        assertEquals(16, request.hash?.length)

        val done = service.download(file, "fakesubs", "7", "cs", forced = false, sdh = true)
        val srt = video.resolveSibling("Seriál - S01E02.cs.sdh.srt")
        assertTrue(Files.exists(srt))
        assertEquals(
            "rw-r--r--",
            java.nio.file.attribute.PosixFilePermissions
                .toString(Files.getPosixFilePermissions(srt)),
            "permissions like the video",
        )
        assertEquals(srt.toString(), done.path)
        val again = assertFailsWith<SubtitleException> { service.download(file, "fakesubs", "7", "cs", forced = false, sdh = true) }
        assertEquals("exists", again.reason, "existing subtitles are not overwritten")
        assertEquals(1, service.downloads(file).size)

        Files.writeString(srt, "upraveno ručně, delší než původní soubor ...........................")
        assertEquals("changed", assertFailsWith<SubtitleException> { service.remove(done.id) }.reason)
        assertTrue(Files.exists(srt), "a changed file stays")
        Files.delete(srt)
        assertEquals(true, service.remove(done.id))
        assertFalse(Files.exists(srt))
        assertEquals(0, service.downloads(file).size)
    }
}
