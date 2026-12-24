/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import javax.sql.DataSource

/** Several statements as one unit: on any error everything is rolled back. */
internal inline fun <T> DataSource.inTransaction(block: (Connection) -> T): T =
    connection.use { c ->
        c.autoCommit = false
        val result = runCatching { block(c).also { c.commit() } }
        if (result.isFailure) runCatching { c.rollback() }
        c.autoCommit = true
        result.getOrThrow()
    }
