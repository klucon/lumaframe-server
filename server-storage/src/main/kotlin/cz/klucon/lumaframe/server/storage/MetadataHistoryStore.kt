/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.ResultSet
import java.time.Instant
import javax.sql.DataSource

/** One change of a title field: old and new value as JSON (null = no value). */
data class MetadataChange(
    val id: Long,
    val itemId: Long,
    val field: String,
    val oldValue: String?,
    val newValue: String?,
    /** user | lock | nfo | filename | tag | provider:<id> */
    val source: String,
    val actor: String?,
    val changedAt: Instant,
)

/** The metadata history of titles, written by database triggers on every change of a field. */
class MetadataHistoryStore(
    private val dataSource: DataSource,
) {
    /** The newest changes of an item first. */
    fun list(
        itemId: Long,
        limit: Int = DEFAULT_LIMIT,
    ): List<MetadataChange> =
        dataSource.connection.use { c ->
            c.prepareStatement("$SELECT WHERE h.item_id = ? ORDER BY h.changed_at DESC, h.id DESC LIMIT ?").use { st ->
                st.setLong(1, itemId)
                st.setInt(2, limit)
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.change()) } }
            }
        }

    fun get(
        itemId: Long,
        changeId: Long,
    ): MetadataChange? =
        dataSource.connection.use { c ->
            c.prepareStatement("$SELECT WHERE h.item_id = ? AND h.id = ?").use { st ->
                st.setLong(1, itemId)
                st.setLong(2, changeId)
                st.executeQuery().use { rs -> if (rs.next()) rs.change() else null }
            }
        }

    private fun ResultSet.change() =
        MetadataChange(
            getLong(1),
            getLong(2),
            getString(3),
            getString(4),
            getString(5),
            getString(6),
            getString(7),
            getTimestamp(8).toInstant(),
        )

    private companion object {
        const val DEFAULT_LIMIT = 200
        const val SELECT =
            "SELECT h.id, h.item_id, h.field, h.old_value::text, h.new_value::text, h.source, " +
                "COALESCE(NULLIF(u.display_name, ''), u.username), h.changed_at " +
                "FROM item_metadata_change h LEFT JOIN user_account u ON u.id = h.actor_id"
    }
}
