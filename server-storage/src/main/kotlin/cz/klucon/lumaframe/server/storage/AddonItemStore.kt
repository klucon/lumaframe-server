/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import javax.sql.DataSource

/** An item of a download add-on with setting values and the result of the last download. */
data class AddonItem(
    val id: Long,
    val extensionId: String,
    val position: Int,
    val enabled: Boolean,
    val values: Map<String, String>,
    val lastRun: Instant?,
    val lastOk: Boolean?,
    val lastMessage: String?,
    val lastCount: Int?,
)

/** The download result of one item. */
data class AddonItemResult(
    val ok: Boolean,
    val message: String?,
    val count: Int,
)

class AddonItemStore(
    private val dataSource: DataSource,
) {
    fun list(extensionId: String): List<AddonItem> =
        query("$SELECT WHERE extension_id = ? ORDER BY position, id") { it.setString(1, extensionId) }

    fun get(id: Long): AddonItem? = query("$SELECT WHERE id = ?") { it.setLong(1, id) }.firstOrNull()

    fun create(
        extensionId: String,
        enabled: Boolean,
        values: Map<String, String>,
    ): Long =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO addon_item (extension_id, position, enabled, item_values) " +
                        "SELECT ?, coalesce(max(position) + 1, 0), ?, ?::jsonb FROM addon_item WHERE extension_id = ? RETURNING id",
                ).use { st ->
                    st.setString(1, extensionId)
                    st.setBoolean(2, enabled)
                    st.setString(3, json(values))
                    st.setString(4, extensionId)
                    st.executeQuery().use { rs ->
                        rs.next()
                        rs.getLong(1)
                    }
                }
        }

    fun update(
        id: Long,
        enabled: Boolean,
        values: Map<String, String>,
    ) = execute("UPDATE addon_item SET enabled = ?, item_values = ?::jsonb WHERE id = ?") {
        it.setBoolean(1, enabled)
        it.setString(2, json(values))
        it.setLong(3, id)
    }

    fun delete(id: Long) = execute("DELETE FROM addon_item WHERE id = ?") { it.setLong(1, id) }

    fun deleteAll(extensionId: String) = execute("DELETE FROM addon_item WHERE extension_id = ?") { it.setString(1, extensionId) }

    /** The download ended; [at] is the start of the run (the check interval counts from it). */
    fun finished(
        id: Long,
        at: Instant,
        result: AddonItemResult,
    ) = execute("UPDATE addon_item SET last_run = ?, last_ok = ?, last_message = ?, last_count = ? WHERE id = ?") {
        it.setTimestamp(1, Timestamp.from(at))
        it.setBoolean(2, result.ok)
        if (result.message == null) it.setNull(3, Types.VARCHAR) else it.setString(3, result.message.take(MAX_MESSAGE))
        it.setInt(4, result.count)
        it.setLong(5, id)
    }

    /** The item is downloaded right away at the next check, regardless of the interval. */
    fun due(id: Long) = execute("UPDATE addon_item SET last_run = NULL WHERE id = ?") { it.setLong(1, id) }

    private fun query(
        sql: String,
        bind: (java.sql.PreparedStatement) -> Unit,
    ): List<AddonItem> =
        dataSource.connection.use { c ->
            c.prepareStatement(sql).use { st ->
                bind(st)
                st.executeQuery().use { rs -> generateSequence { if (rs.next()) item(rs) else null }.toList() }
            }
        }

    private fun execute(
        sql: String,
        bind: (java.sql.PreparedStatement) -> Unit,
    ) = dataSource.connection.use { c ->
        c.prepareStatement(sql).use { st ->
            bind(st)
            st.executeUpdate()
        }
    }

    private fun item(rs: ResultSet) =
        AddonItem(
            rs.getLong("id"),
            rs.getString("extension_id"),
            rs.getInt("position"),
            rs.getBoolean("enabled"),
            (Json.parseToJsonElement(rs.getString("item_values")) as JsonObject)
                .mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
                .toMap(),
            rs.getTimestamp("last_run")?.toInstant(),
            rs.getBoolean("last_ok").takeUnless { rs.wasNull() },
            rs.getString("last_message"),
            rs.getInt("last_count").takeUnless { rs.wasNull() },
        )

    private fun json(values: Map<String, String>) = JsonObject(values.mapValues { JsonPrimitive(it.value) }).toString()

    private companion object {
        const val SELECT =
            "SELECT id, extension_id, position, enabled, item_values::text AS item_values, last_run, last_ok, last_message, " +
                "last_count FROM addon_item"
        const val MAX_MESSAGE = 500
    }
}
