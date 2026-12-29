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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Display boards. */
class DisplayBoardStoreTest {
    private lateinit var db: Database

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun crud() {
        val boards = DisplayBoardStore(db.dataSource)
        val hall = boards.create("Klubovna", """[{"type": "clock"}]""", 20)
        boards.create("Chodba", "[]", 15)
        assertEquals(listOf("Chodba", "Klubovna"), boards.list().map { it.name })
        assertTrue(boards.update(hall.id, "Klubovna", """[{"type": "text", "title": "Trénink"}]""", 30))
        val changed = boards.get(hall.id)!!
        assertEquals(30, changed.seconds)
        assertTrue("Trénink" in changed.slides)
        assertTrue(boards.delete(hall.id))
        assertNull(boards.get(hall.id))
        assertFalse(boards.update(hall.id, "X", "[]", 15))
    }
}
