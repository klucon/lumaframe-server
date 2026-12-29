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
        actorId: Long? = null,
    ): Boolean =
        changing(actorId) { c ->
            val exists =
                c.prepareStatement("SELECT 1 FROM item WHERE id = ?").use { st ->
                    st.setLong(1, itemId)
                    st.executeQuery().use { it.next() }
                }
            if (exists && values.isNotEmpty()) {
                c
                    .prepareStatement(
                        "INSERT INTO item_override (item_id, field, value) VALUES (?, ?, ?::jsonb) " +
                            "ON CONFLICT (item_id, field) DO UPDATE SET value = EXCLUDED.value, changed_at = now(), pinned = false",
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

    /**
     * Locks fields with their current values (field → JSON): stored like a manual edit, so a scan or an add-on cannot
     * change them; an existing manual edit keeps its value and becomes locked. Returns false when the item does not exist.
     */
    fun lock(
        itemId: Long,
        values: Map<String, String>,
        actorId: Long? = null,
    ): Boolean =
        changing(actorId) { c ->
            val exists =
                c.prepareStatement("SELECT 1 FROM item WHERE id = ?").use { st ->
                    st.setLong(1, itemId)
                    st.executeQuery().use { it.next() }
                }
            if (exists && values.isNotEmpty()) {
                c
                    .prepareStatement(
                        "INSERT INTO item_override (item_id, field, value, locked, pinned) VALUES (?, ?, ?::jsonb, true, true) " +
                            "ON CONFLICT (item_id, field) DO UPDATE SET locked = true",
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

    /**
     * Unlocks a field: a pinned value disappears (the field follows its source again), a manual edit stays.
     * Returns false when the field was not locked.
     */
    fun unlock(
        itemId: Long,
        field: String,
        actorId: Long? = null,
    ): Boolean =
        changing(actorId) { c ->
            listOf(
                "DELETE FROM item_override WHERE item_id = ? AND field = ? AND locked AND pinned",
                "UPDATE item_override SET locked = false WHERE item_id = ? AND field = ? AND locked",
            ).sumOf { sql ->
                c.prepareStatement(sql).use { st ->
                    st.setLong(1, itemId)
                    st.setString(2, field)
                    st.executeUpdate()
                }
            } > 0
        }

    /** Locked fields of an item. */
    fun locked(itemId: Long): Set<String> =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT field FROM item_override WHERE item_id = ? AND locked").use { st ->
                st.setLong(1, itemId)
                st.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
            }
        }

    /** Returns a field to its original value (NFO, add-on); returns false when there was no manual edit. */
    fun remove(
        itemId: Long,
        field: String,
        actorId: Long? = null,
    ): Boolean =
        changing(actorId) { c ->
            c.prepareStatement("DELETE FROM item_override WHERE item_id = ? AND field = ?").use { st ->
                st.setLong(1, itemId)
                st.setString(2, field)
                st.executeUpdate() > 0
            }
        }

    /** A change in one transaction that records its author in the metadata history (, lumaframe.actor). */
    private fun <T> changing(
        actorId: Long?,
        block: (Connection) -> T,
    ): T =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                c.prepareStatement("SELECT set_config('lumaframe.actor', ?, true)").use { st ->
                    st.setString(1, actorId?.toString().orEmpty())
                    st.executeQuery().close()
                }
                block(c).also { c.commit() }
            } catch (e: java.sql.SQLException) {
                c.rollback()
                throw e
            } finally {
                c.autoCommit = true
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
