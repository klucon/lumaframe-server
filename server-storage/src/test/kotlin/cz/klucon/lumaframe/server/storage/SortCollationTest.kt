/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SortCollationTest {
    @AfterTest
    fun reset() = SortCollation.use(null)

    @Test
    fun titlesFollowTheServerLanguage() {
        TestDatabase.fresh().use { db ->
            val store = SetupStore(db.dataSource)

            fun sorted(): List<String> =
                db.dataSource.connection.use { c ->
                    c.createStatement().use { st ->
                        st
                            .executeQuery(
                                "SELECT t FROM unnest(ARRAY['His Girl Friday', 'Charade', 'Detour']) t " +
                                    "ORDER BY t COLLATE ${SortCollation.sql}",
                            ).use { rs -> generateSequence { if (rs.next()) rs.getString(1) else null }.toList() }
                    }
                }
            store.setSetting(SortCollation.SERVER_LANGUAGE, "en")
            assertEquals(listOf("Charade", "Detour", "His Girl Friday"), sorted())
            store.setSetting(SortCollation.SERVER_LANGUAGE, "cs")
            assertEquals(listOf("Detour", "His Girl Friday", "Charade"), sorted(), "Czech: \"ch\" sorts after \"h\"")
        }
    }
}
