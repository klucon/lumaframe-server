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
import kotlin.test.assertTrue

/** #613: requests of members, the administrator answer and fulfilment by the exact TMDB ID of the same kind. */
class MediaRequestStoreTest {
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

    private fun exec(sql: String) {
        db.dataSource.connection.use { c -> c.createStatement().use { it.execute(sql) } }
    }

    private fun user(
        name: String,
        display: String,
    ) = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('$name', '$display', 'x', 'user') RETURNING id")

    @Test
    fun requestsAnswersAndFulfilment() {
        val anna = user("a", "Anna")
        val bob = user("b", "Bob")
        val store = MediaRequestStore(db.dataSource)
        val film = store.add(anna, null, NewMediaRequest("movie", "Pelíšky", 1999, "10514", null))!!
        val series = store.add(anna, null, NewMediaRequest("series", "Pelíšky", null, "10514", "seriál stejného ID"))!!
        val other = store.add(bob, null, NewMediaRequest("movie", "Bez ID", null, null, null))!!

        assertEquals(listOf(series, film), store.list(anna).map { it.id }, "own ones, newest first")
        assertEquals(3, store.list(null).size, "the administrator sees all")
        assertEquals("Anna", store.get(film)!!.userName)

        assertFalse(store.withdraw(anna, other), "not own")
        assertTrue(store.answer(other, "approved", "Seženu"))
        assertFalse(store.withdraw(bob, other), "only an open request can be withdrawn")

        val library = id("INSERT INTO library (name, type) VALUES ('Filmy', 'movies') RETURNING id")
        val item =
            id(
                "INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) " +
                    "VALUES ($library, 'movie', '/p', 'Pelíšky', 'Pelíšky', 1) RETURNING id",
            )
        exec("INSERT INTO external_id (item_id, provider, value) VALUES ($item, 'tmdb', '10514')")
        val done = store.fulfil()
        assertEquals(listOf(film), done.map { it.id }, "only the film: the series has the same ID but another kind")
        assertEquals("done", store.get(film)!!.status)
        assertEquals(item, store.get(film)!!.itemId)
        assertEquals("open", store.get(series)!!.status)
        assertEquals(emptyList(), store.fulfil(), "only once")
    }

    @Test
    fun tooManyOpenRequests() {
        val user = user("a", "A")
        val store = MediaRequestStore(db.dataSource)
        repeat(MediaRequestStore.MAX_OPEN) { store.add(user, null, NewMediaRequest("movie", "Film $it", null, null, null)) }
        assertEquals(null, store.add(user, null, NewMediaRequest("movie", "Navíc", null, null, null)))
    }
}
