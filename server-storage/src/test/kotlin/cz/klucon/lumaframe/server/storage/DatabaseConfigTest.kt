/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class DatabaseConfigTest {
    @Test
    fun convertsUrlToJdbc() {
        val c = DatabaseConfig.parse("postgresql://lumaframe:tajne@lumaframe-db:5432/lumaframe")
        assertEquals("jdbc:postgresql://lumaframe-db:5432/lumaframe", c.jdbcUrl)
        assertEquals("lumaframe", c.user)
        assertEquals("tajne", c.password)
    }

    @Test
    fun defaultPortAndPasswordDecoding() {
        val c = DatabaseConfig.parse("postgresql://u:p%40ss%3Aw@db/media?sslmode=require")
        assertEquals("jdbc:postgresql://db:5432/media?sslmode=require", c.jdbcUrl)
        assertEquals("p@ss:w", c.password)
    }

    @Test
    fun passwordIsNotPrinted() {
        assertFalse("tajne" in DatabaseConfig.parse("postgresql://u:tajne@db/m").toString())
    }

    @Test
    fun rejectsInvalidUrl() {
        assertFailsWith<IllegalArgumentException> { DatabaseConfig.parse("mysql://u:p@db/m") }
        assertFailsWith<IllegalArgumentException> { DatabaseConfig.parse("postgresql://db/m") }
        assertFailsWith<IllegalArgumentException> { DatabaseConfig.parse("postgresql://u:p@db/") }
    }
}
