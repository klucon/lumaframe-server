/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import javax.sql.DataSource

/** Manual metadata edits: field → value (JSON), with the highest priority. */
class OverrideStore(
    private val dataSource: DataSource,
) {
    fun get(itemId: Long): Map<String, String> = dataSource.connection.use { c -> load(c, itemId) }

    /** Stores manual field values (JSON); returns false when the item does not exist. */
    fun set(
        itemId: Long,
        values: Map<String, String>,
    ): Boolean =
        dataSource.connection.use { c ->
            val exists =
                c.prepareStatement("SELECT 1 FROM item WHERE id = ?").use { st ->
                    st.setLong(1, itemId)
                    st.executeQuery().use { it.next() }
                }
            if (exists && values.isNotEmpty()) {
                c
                    .prepareStatement(
                        "INSERT INTO item_override (item_id, field, value) VALUES (?, ?, ?::jsonb) " +
                            "ON CONFLICT (item_id, field) DO UPDATE SET value = EXCLUDED.value, changed_at = now()",
                    ).use { st ->
                        values.forEach { (field, json) ->
                            st.setLong(1, itemId)
                            st.setString(2, field)
                            st.setString(3, json)
                            st.addBatch()
                        }
                        st.executeBatch()
                    }
            }
            exists
        }

    /** Returns a field to its original value (NFO, add-on); returns false when there was no manual edit. */
    fun remove(
        itemId: Long,
        field: String,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM item_override WHERE item_id = ? AND field = ?").use { st ->
                st.setLong(1, itemId)
                st.setString(2, field)
                st.executeUpdate() > 0
            }
        }

    internal companion object {
        /** field → (JSON, text for a string) */
        fun load(
            c: Connection,
            itemId: Long,
        ): Map<String, String> =
            c.prepareStatement("SELECT field, value::text FROM item_override WHERE item_id = ?").use { st ->
                st.setLong(1, itemId)
                st.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getString(2)) } }
            }
    }
}
