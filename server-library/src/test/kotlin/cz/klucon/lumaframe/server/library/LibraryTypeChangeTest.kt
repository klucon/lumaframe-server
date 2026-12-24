/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.storage.CatalogStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ScanStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Changing the library type (for example YouTube from videos to series) must not delete watch status or favourites. */
class LibraryTypeChangeTest {
    private val root: Path = createTempDirectory("lumaframe-type-change")
    private lateinit var db: Database
    private lateinit var scanStore: ScanStore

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

    private fun setup(): Triple<CatalogStore, SetupStore, LibraryScanner> {
        db = TestDatabase.fresh()
        val catalog = CatalogStore(db.dataSource)
        val setup = SetupStore(db.dataSource)
        scanStore = ScanStore(db.dataSource)
        return Triple(catalog, setup, LibraryScanner(catalog, scanStore, setup))
    }

    @Test
    fun libraryTypeChangeKeepsWatchState() {
        file("youtube/Kanál/tvshow.nfo", "<tvshow><title>Kanál</title></tvshow>")
        file("youtube/Kanál/Season 2021/Kanál - S2021E1001 - Video [a1].mp4")
        val (_, setup, scanner) = setup()
        val lib = setup.createLibrary("YouTube", LibraryType.VIDEOS, listOf(root.resolve("youtube").toString())).id
        scanner.scan(lib, scanStore.requestScan(lib).first)

        fun single(sql: String): Long =
            db.dataSource.connection.use { c ->
                c.createStatement().use { st -> st.executeQuery(sql).use { r -> r.next().let { r.getLong(1) } } }
            }
        val video = single("SELECT id FROM item WHERE library_id = $lib AND kind = 'video'")
        val user =
            single("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('u', 'U', 'x', 'user') RETURNING id")
        single("INSERT INTO user_item_data (user_id, item_id, position_ms, played) VALUES ($user, $video, 5000, true) RETURNING id")
        single("INSERT INTO favorite (user_id, item_id) VALUES ($user, $video) RETURNING id")

        setup.updateLibrary(lib, null, LibraryType.SHOWS, null)
        scanner.scan(lib, scanStore.requestScan(lib).first)
        val episode = single("SELECT id FROM item WHERE library_id = $lib AND kind = 'episode'")
        assertEquals(0, single("SELECT count(*) FROM item WHERE kind = 'video'"))
        assertEquals(episode, single("SELECT item_id FROM user_item_data WHERE user_id = $user AND played"), "watched state kept")
        assertEquals(5000, single("SELECT position_ms FROM user_item_data WHERE user_id = $user"))
        assertEquals(episode, single("SELECT item_id FROM favorite WHERE user_id = $user"), "favourite kept")
    }
}
