/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LiveGuideStoreTest {
    private lateinit var db: Database

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun count(): Long =
        db.dataSource.connection.use { c ->
            c.createStatement().executeQuery("SELECT count(*) FROM live_programme").use { rs -> rs.next().let { rs.getLong(1) } }
        }

    @Test
    fun errorInMiddleOfReplacementDeletesNothing() {
        // a non-SQL exception must not commit a deleted guide by switching autoCommit
        val store = LiveGuideStore(db.dataSource)
        val now = Instant.parse("2026-12-19T20:00:00Z")
        store.replace(listOf("ct1"), listOf(LiveProgramme("ct1", now, now.plusSeconds(3600), "Zprávy", null)), now.minusSeconds(86_400))
        assertEquals(1, count())
        val broken =
            object : AbstractList<LiveProgramme>() {
                override val size = 1

                override fun get(index: Int): LiveProgramme = throw IllegalStateException("rozbitý zdroj")
            }
        assertFailsWith<IllegalStateException> { store.replace(listOf("ct1"), broken, now.minusSeconds(86_400)) }
        assertEquals(1, count(), "the guide stayed")
    }
}
