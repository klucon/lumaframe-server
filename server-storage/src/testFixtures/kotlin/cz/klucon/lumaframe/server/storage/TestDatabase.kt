/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import org.junit.jupiter.api.Assumptions.assumeTrue

/** A test database from LUMAFRAME_TEST_DATABASE_URL with an empty schema and the migrations applied. */
object TestDatabase {
    fun fresh(): Database {
        val url = System.getenv("LUMAFRAME_TEST_DATABASE_URL")
        assumeTrue(!url.isNullOrBlank(), "LUMAFRAME_TEST_DATABASE_URL is not set – integration tests skipped")
        val db = Database(DatabaseConfig.parse(url!!))
        db.dataSource.connection.use { c ->
            // A safeguard: the schema is dropped only in a database whose name ends in _dev or _test (never in production).
            val name =
                c.createStatement().executeQuery("SELECT current_database()").use {
                    it.next()
                    it.getString(1)
                }
            check(name.endsWith("_dev") || name.endsWith("_test")) {
                "The test database must be named *_dev or *_test (it is '$name') – the tests wipe it"
            }
            c.createStatement().execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public")
        }
        db.migrate()
        return db
    }
}
