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
import kotlin.test.assertTrue

/** Photo backup from phones. */
class PhoneBackupStoreTest {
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

    @Test
    fun deduplicatesByHashPerUser() {
        val library = id("INSERT INTO library (name, type) VALUES ('Fotky', 'photos')")
        val user = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('a', 'A', 'x', 'user')")
        val other = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('b', 'B', 'x', 'user')")
        val store = PhoneBackupStore(db.dataSource)
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        assertTrue(store.add(user, library, a, "/p/1.jpg", 10))
        assertFalse(store.add(user, library, a, "/p/2.jpg", 10))
        assertTrue(store.add(other, library, a, "/p/3.jpg", 10))
        assertEquals(setOf(a), store.existing(user, listOf(a, b)))
        val stats = store.stats(user)
        assertEquals(1, stats.count)
        assertNotNull(stats.lastAt)
    }
}
