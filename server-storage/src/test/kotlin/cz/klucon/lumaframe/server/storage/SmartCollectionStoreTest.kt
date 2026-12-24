/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmartCollectionStoreTest {
    @Test
    fun savedFilterSelectsUnwatchedShortNewMovies() =
        TestDatabase.fresh().use { db ->
            fun id(sql: String) =
                db.dataSource.connection.use { c ->
                    c.createStatement().use { st ->
                        st.executeQuery(sql).use {
                            it.next()
                            it.getLong(1)
                        }
                    }
                }

            fun sql(statement: String) = db.dataSource.connection.use { c -> c.createStatement().use { it.execute(statement) } }
            val user =
                id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('a', 'A', 'x', 'user') RETURNING id")
            val library = id("INSERT INTO library (name, type) VALUES ('Filmy', 'movies') RETURNING id")

            fun movie(
                title: String,
                year: Int,
                minutes: Int,
                daysAgo: Int,
            ): Long {
                val item =
                    id(
                        "INSERT INTO item (library_id, kind, path, title, sort_title, year, seen_scan, added_at) " +
                            "VALUES ($library, 'movie', '/m/$title', '$title', '$title', $year, 1, " +
                            "now() - interval '$daysAgo days') RETURNING id",
                    )
                sql(
                    "INSERT INTO media_file (item_id, path, size_bytes, modified_at, media_info) " +
                        "VALUES ($item, '/m/$title.mkv', 1, now(), '{\"durationMs\": ${minutes * 60_000L}}')",
                )
                return item
            }
            movie("Alfa", 1999, 90, 2)
            val seen = movie("Beta", 2005, 95, 3)
            movie("Gama", 2010, 150, 1)
            movie("Delta", 2012, 80, 40)
            sql("INSERT INTO user_item_data (user_id, item_id, played) VALUES ($user, $seen, true)")

            val store = SmartCollectionStore(db.dataSource)
            val filter = SmartFilter(kinds = setOf("movie"), unwatched = true, maxMinutes = 100, addedDays = 7)
            val id = store.create(user, null, "Krátké nové", filter, pinned = true)
            val saved = store.list(user, null).single()
            assertEquals(filter, saved.filter, "the filter survives storing to JSON")
            assertTrue(saved.pinned)
            assertEquals(listOf("Alfa"), store.items(saved.filter, listOf(library), user, null, 50).map { it.title })

            val byYear = SmartFilter(yearFrom = 2000, sort = "year")
            assertEquals(listOf("Delta", "Gama", "Beta"), store.items(byYear, listOf(library), user, null, 50).map { it.title })
            assertEquals(emptyList(), store.items(byYear, emptyList(), user, null, 50), "only visible libraries")

            assertTrue(store.update(id, user, null, "Přejmenováno", null, false))
            assertEquals("Přejmenováno", store.get(id, user, null)?.name)
            assertFalse(store.get(id, user, null)!!.pinned)
            assertNull(store.get(id, user + 1, null), "another user's collection is not visible")
            assertFalse(store.delete(id, user + 1, null))
            assertTrue(store.delete(id, user, null))
        }
}
