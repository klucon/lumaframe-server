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
import kotlin.test.assertNull

/** Photo timeline: months from the newest, photos without a date separately, paging. */
class PhotoTimelineTest {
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

    private fun photo(
        library: Long,
        name: String,
        taken: String?,
    ): Long {
        val item =
            id(
                "$INSERT ($library, 'photo', '/fotky/$name', '$name', '$name', 1) RETURNING id",
            )
        if (taken != null) {
            db.dataSource.connection.use { c ->
                c.createStatement().execute(
                    "INSERT INTO item_field (item_id, field, value, source) VALUES ($item, 'taken', '\"$taken\"', 'tag')",
                )
            }
        }
        return item
    }

    @Test
    fun monthsAndMissingDate() {
        val lib = SetupStore(db.dataSource).createLibrary("Fotky", LibraryType.PHOTOS, listOf("/fotky")).id
        photo(lib, "a", "2023-04-04T13:07:32")
        val newest = photo(lib, "b", "2023-04-20T08:00:00")
        photo(lib, "c", "2025-01-28T14:30:05")
        photo(lib, "d", null)
        val timeline = PhotoTimelineQueries(db.dataSource)
        val months = timeline.months(lib)
        assertEquals(listOf("2025-01" to 1, "2023-04" to 2, "undated" to 1), months.map { it.month to it.count })
        assertEquals(newest, months[1].cover?.id, "preview = the newest photo of the month")
        val page = timeline.photos(lib, "2023-04", 0, 1)!!
        assertEquals(2, page.total)
        assertEquals(listOf("b"), page.items.map { it.title }, "from the newest")
        assertEquals(listOf("a"), timeline.photos(lib, "2023-04", 1, 1)!!.items.map { it.title })
        assertEquals(listOf("d"), timeline.photos(lib, "undated", 0, 10)!!.items.map { it.title })
        assertNull(timeline.photos(lib, "2023-13", 0, 10), "invalid month")
        assertNull(timeline.photos(lib, "'; DROP TABLE item; --", 0, 10))
    }

    private companion object {
        const val INSERT = "INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) VALUES"
    }
}
