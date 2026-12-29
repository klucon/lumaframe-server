/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Quick jump of a library (big test 27. 12.): letters in the order of the list, numbers and quotes as #. */
class LibraryLettersTest {
    private lateinit var db: Database

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun exec(sql: String) = db.dataSource.connection.use { c -> c.createStatement().use { it.execute(sql) } }

    private fun id(sql: String): Long =
        db.dataSource.connection.use { c ->
            c.createStatement().executeQuery("$sql RETURNING id").use {
                it.next()
                it.getLong(1)
            }
        }

    @Test
    fun lettersFollowTheListOrder() {
        val library = id("INSERT INTO library (name, type) VALUES ('Filmy', 'movies')")
        listOf("2012", "„Čtyři vraždy stačí, drahoušku“", "Akt", "Afrika", "Babovřesky", "anděl Páně").forEachIndexed { n, title ->
            exec(
                "INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) " +
                    "VALUES ($library, 'movie', '/m/$n', '$title', '$title', 1)",
            )
        }
        val queries = CatalogQueries(db.dataSource)
        val letters = queries.letters(library, setOf("movie"))
        val list = queries.page(library, setOf("movie"), ItemSort.TITLE, null, 100).items.map { it.title }
        assertEquals(listOf("#" to 2, "A" to 3, "B" to 1), letters.map { it.letter to it.count })
        // the position of each letter's first title matches the list by title
        letters.forEach { l ->
            val title = list[l.first]
            val first = title.first()
            assertEquals(l.letter, if (first.isLetter()) first.uppercase() else "#")
        }
    }
}
