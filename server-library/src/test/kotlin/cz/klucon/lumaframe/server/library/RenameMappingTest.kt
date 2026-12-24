/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.library.renamer.MediaRenamer
import cz.klucon.lumaframe.server.storage.CatalogStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.EpisodeMappingStore
import cz.klucon.lumaframe.server.storage.RenamePlanStore
import cz.klucon.lumaframe.server.storage.ScanStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Renaming manually assigned episodes and undo without empty folders. */
class RenameMappingTest {
    private val root: Path = createTempDirectory("lumaframe-rename")
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
        root.toFile().deleteRecursively() // only the test's own temporary folder
    }

    private fun file(
        rel: String,
        text: String = "",
    ) {
        val p = root.resolve(rel)
        Files.createDirectories(p.parent)
        Files.writeString(p, text)
    }

    @Test
    fun renameByManualAssignmentAndRevertWithoutEmptyFolders() {
        // file S09E09 manually as 1×03 goes into the first season folder; undo deletes only the folders the rename created
        val nfo = "<tvshow><title>Seriál</title><year>2019</year><uniqueid type=\"tmdb\">87108</uniqueid></tvshow>"
        for (dir in listOf("volne", "slozky/Rada 1", "slozky/Season 09")) {
            file("serialy/${dir.substringBefore('/')}/tvshow.nfo", nfo.replace("Seriál", dir.substringBefore('/')))
            if (dir != "slozky/Season 09") file("serialy/$dir/x S01E01.mkv")
            if (dir != "slozky/Rada 1") file("serialy/$dir/x.S09E09.mkv")
        }
        Files.move(root.resolve("serialy/slozky/Rada 1"), root.resolve("serialy/slozky/S1"))
        db = TestDatabase.fresh()
        val setup = SetupStore(db.dataSource)
        val scans = ScanStore(db.dataSource)
        val shows = setup.createLibrary("Seriály", LibraryType.SHOWS, listOf(root.resolve("serialy").toString())).id
        val scanner = LibraryScanner(CatalogStore(db.dataSource), scans, setup)
        scanner.scan(shows, scans.requestScan(shows).first)
        val store = RenamePlanStore(db.dataSource)
        val renamer = MediaRenamer(store)
        val mapping = EpisodeMappingStore(db.dataSource)
        val nines =
            db.dataSource.connection.use { c ->
                c.createStatement().executeQuery("SELECT id FROM item WHERE kind = 'episode' AND episode_number = 9").use { rs ->
                    buildList { while (rs.next()) add(rs.getLong(1)) }
                }
            }
        assertEquals(2, nines.size)
        nines.forEach { mapping.set(it, 1, 3, null) }

        fun tree() =
            Files.walk(root.resolve("serialy")).use { s ->
                s
                    .map { root.relativize(it).toString() }
                    .sorted()
                    .toList()
            }
        val before = tree()
        val plan = renamer.plan(shows)
        assertTrue(renamer.apply(plan) > 0)
        assertEquals("applied", store.plan(plan)?.status, store.ops(plan).toString())
        for (name in listOf("volne", "slozky")) {
            assertTrue(Files.exists(root.resolve("serialy/$name (2019) {tmdb-87108}/Season 01/$name - S01E03.mkv")), tree().toString())
        }
        assertFalse(Files.exists(root.resolve("serialy/volne (2019) {tmdb-87108}/Season 09")))
        renamer.undo(plan)
        assertEquals(before, tree(), "exactly the original files and folders")
    }
}
