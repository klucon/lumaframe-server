/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Scene bookmarks. */
class SceneBookmarkStoreTest {
    private lateinit var db: Database

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun id(sql: String): Long =
        db.dataSource.connection.use { c ->
            c.createStatement().executeQuery("$sql RETURNING id").use {
                it.next()
                it.getLong(1)
            }
        }

    private fun movie(
        library: Long,
        title: String,
    ) = id("INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) VALUES ($library, 'movie', '/$title', 'x', 'x', 1)")

    @Test
    fun bookmarksOfUserAndProfile() {
        val library = id("INSERT INTO library (name, type) VALUES ('Filmy', 'movies')")
        val other = id("INSERT INTO library (name, type) VALUES ('Jiné', 'movies')")
        val film = movie(library, "Film")
        val hidden = movie(other, "Jiny")
        val user = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('o', 'O', 'x', 'admin')")
        val store = SceneBookmarkStore(db.dataSource)

        val late = assertNotNull(store.add(user, null, film, null, 90_000, "Honička"))
        store.add(user, null, film, null, 10_000, "")
        store.add(user, null, hidden, null, 5_000, "")
        assertEquals(listOf(10_000L, 90_000L), store.list(user, null, listOf(library), film).map { it.positionMs })
        assertEquals(listOf(film, film), store.list(user, null, listOf(library)).map { it.item.id })
        assertEquals(3, store.list(user, null, listOf(library, other)).size)

        assertTrue(store.setNote(user, null, late, "Finále"))
        assertEquals("Finále", store.list(user, null, listOf(library), film).last().note)
        assertFalse(store.delete(user + 1, null, late))
        assertTrue(store.delete(user, null, late))
        assertEquals(1, store.list(user, null, listOf(library), film).size)

        repeat(SceneBookmarkStore.MAX_PER_ITEM - 1) { store.add(user, null, film, null, it.toLong(), "") }
        assertNull(store.add(user, null, film, null, 1, ""))
    }
}
