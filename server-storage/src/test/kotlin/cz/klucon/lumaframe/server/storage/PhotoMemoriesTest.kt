/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.LocalDate
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Memories in photos. */
class PhotoMemoriesTest {
    private lateinit var db: Database
    private var library = 0L

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        library = id("INSERT INTO library (name, type) VALUES ('Fotky', 'photos')")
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

    private fun photos(
        day: String,
        count: Int,
    ) = repeat(count) { n ->
        val item =
            id(
                "INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) " +
                    "VALUES ($library, 'photo', '/f/$day-$n.jpg', '$day $n', '$day $n', 1)",
            )
        db.dataSource.connection.use { c ->
            val taken = "%sT10:%02d:00".format(day, n)
            c.createStatement().execute(
                "INSERT INTO item_field (item_id, field, value, source) VALUES ($item, 'taken', '\"$taken\"', 'tag')",
            )
        }
    }

    @Test
    fun onThisDayAndEvents() {
        photos("2024-12-27", 3)
        photos("2021-12-27", 2)
        photos("2021-12-28", 1)
        photos("2026-12-27", 1)
        // a trip: three days with one day without photos in between
        photos("2025-07-10", 6)
        photos("2025-07-11", 6)
        photos("2025-07-13", 6)
        // a lone day is not an event
        photos("2025-08-01", 10)
        val memories = PhotoMemoriesQueries(db.dataSource)

        val today = memories.onThisDay(library, LocalDate.of(2026, 12, 27))
        assertEquals(listOf(2 to 3, 5 to 2), today.map { it.yearsAgo to it.total })
        assertEquals(listOf("2024-12-27 0", "2024-12-27 1", "2024-12-27 2"), today[0].items.map { it.title })

        val events = memories.events(library)
        assertEquals(
            listOf(Triple(LocalDate.of(2025, 7, 10), LocalDate.of(2025, 7, 13), 18)),
            events.map { Triple(it.from, it.to, it.count) },
        )
        assertEquals("2025-07-13 5", events[0].cover?.title)

        val page = memories.photos(library, LocalDate.of(2025, 7, 10), LocalDate.of(2025, 7, 13), 5, 3)
        assertEquals(18, page.total)
        assertEquals(listOf("2025-07-10 5", "2025-07-11 0", "2025-07-11 1"), page.items.map { it.title })
    }
}
