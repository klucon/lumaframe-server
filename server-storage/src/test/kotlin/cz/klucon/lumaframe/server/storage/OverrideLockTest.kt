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

/** Metadata lock: pinning current values, locking manual edits and unlocking. */
class OverrideLockTest {
    private lateinit var db: Database
    private lateinit var store: OverrideStore
    private var item = 0L

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        store = OverrideStore(db.dataSource)
        item =
            db.dataSource.connection.use { c ->
                val library =
                    c.createStatement().executeQuery("INSERT INTO library (name, type) VALUES ('F', 'movies') RETURNING id").use {
                        it.next()
                        it.getLong(1)
                    }
                c
                    .createStatement()
                    .executeQuery(
                        "INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) " +
                            "VALUES ($library, 'movie', '/f/a', 'A', 'A', 1) RETURNING id",
                    ).use {
                        it.next()
                        it.getLong(1)
                    }
            }
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun pinAndUnlock() {
        assertTrue(store.lock(item, mapOf("plot" to "\"Original\"")))
        assertEquals(setOf("plot"), store.locked(item))
        assertEquals("\"Original\"", store.get(item)["plot"], "the current value is pinned")
        assertTrue(store.unlock(item, "plot"))
        assertEquals(emptyMap(), store.get(item), "a pinned value disappears with the lock")
        assertFalse(store.unlock(item, "plot"), "nothing to unlock")
    }

    @Test
    fun lockingAManualEditKeepsIt() {
        store.set(item, mapOf("title" to "\"Mine\""))
        store.lock(item, mapOf("title" to "\"Ignored\""))
        assertEquals("\"Mine\"", store.get(item)["title"], "locking keeps the manual value")
        assertTrue(store.unlock(item, "title"))
        assertEquals("\"Mine\"", store.get(item)["title"], "unlocking keeps the manual edit")
        assertEquals(emptySet(), store.locked(item))
    }

    @Test
    fun editingAPinnedFieldMakesItManual() {
        store.lock(item, mapOf("year" to "1999"))
        store.set(item, mapOf("year" to "2000"))
        store.unlock(item, "year")
        assertEquals("2000", store.get(item)["year"], "an edited pinned value is a manual edit, it stays after unlocking")
    }
}
