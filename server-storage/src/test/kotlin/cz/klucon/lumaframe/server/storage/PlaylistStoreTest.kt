/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import cz.klucon.lumaframe.server.domain.LibraryType
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Playlists: owner, item order, library visibility, removal. */
class PlaylistStoreTest {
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
        db.dataSource.connection.use { c -> c.createStatement().executeQuery(sql).use { rs -> rs.next().let { rs.getLong(1) } } }

    private fun track(
        library: Long,
        title: String,
    ): Long = id("$INSERT ($library, 'track', '/$title', '$title', '${title.lowercase()}', 1) RETURNING id")

    @Test
    fun playlistItemsAndOwner() {
        val user = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('a', 'A', 'x', 'user') RETURNING id")
        val music = SetupStore(db.dataSource).createLibrary("Hudba", LibraryType.MUSIC, listOf("/hudba")).id
        val other = SetupStore(db.dataSource).createLibrary("Jiná", LibraryType.MUSIC, listOf("/jina")).id
        val a = track(music, "Alfa")
        val b = track(music, "Beta")
        val c = track(other, "Gama")
        val store = PlaylistStore(db.dataSource)
        val list = store.create(user, null, "Na noc")!!
        assertEquals(3, store.add(list, listOf(b, c, a)))
        assertEquals(listOf("Beta", "Alfa"), store.items(list, listOf(music)).map { it.title }, "order, only visible libraries")
        assertTrue(store.remove(list, 0))
        assertEquals(listOf("Gama", "Alfa"), store.items(list, listOf(music, other)).map { it.title })
        assertEquals(2, store.get(user, null, list)!!.count)
        assertNull(store.get(user, 777, list), "another profile does not see the playlist")
        assertFalse(store.rename(user, 777, list, "Cizí"))
        assertTrue(store.rename(user, null, list, "Večer"))
        assertEquals("Večer", store.list(user, null).single().name)
        assertTrue(store.delete(user, null, list))
        assertEquals(emptyList(), store.list(user, null))
    }

    private companion object {
        const val INSERT = "INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) VALUES"
    }
}
