/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import javax.sql.DataSource

/** Library check findings marked "ignore": (code, key). */
class IgnoreStore(
    private val dataSource: DataSource,
) {
    fun list(libraryId: Long): Set<Pair<String, String>> =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT code, key FROM check_ignore WHERE library_id = ?").use { st ->
                st.setLong(1, libraryId)
                st.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1) to rs.getString(2)) } }
            }
        }

    fun set(
        libraryId: Long,
        code: String,
        key: String,
        ignored: Boolean,
    ) {
        dataSource.connection.use { c ->
            val sql =
                if (ignored) {
                    "INSERT INTO check_ignore (library_id, code, key) VALUES (?, ?, ?) ON CONFLICT DO NOTHING"
                } else {
                    "DELETE FROM check_ignore WHERE library_id = ? AND code = ? AND key = ?"
                }
            c.prepareStatement(sql).use { st ->
                st.setLong(1, libraryId)
                st.setString(2, code)
                st.setString(3, key)
                st.executeUpdate()
            }
        }
    }
}
