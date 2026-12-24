/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.sql.ResultSet
import java.time.Instant
import javax.sql.DataSource

/** A stored add-on state; secrets are encrypted (only the registry decrypts them at run time). */
data class StoredExtension(
    val id: String,
    val enabled: Boolean,
    val position: Int,
    val settings: Map<String, String>,
    val sealedSecrets: Map<String, String>,
    /** null = all suitable libraries */
    val libraryIds: List<Long>?,
    val updatedAt: Instant?,
)

/** Add-on image statistics. */
data class ExtensionImageStats(
    val found: Int,
    val missing: Int,
    val lastLookup: Instant?,
)

/** An event in the add-on log. */
data class ExtensionEvent(
    val at: Instant,
    val level: String,
    val text: EventText,
)

/** Add-on state. An add-on without a row is disabled with default settings. */
class ExtensionStore(
    private val dataSource: DataSource,
) {
    fun all(): Map<String, StoredExtension> =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT * FROM extension").use { st ->
                st.executeQuery().use { rs -> buildMap { while (rs.next()) rs.toStored().let { put(it.id, it) } } }
            }
        }

    fun get(id: String): StoredExtension? = all()[id]

    /** Stores the whole add-on state (insert or replace). */
    fun save(state: StoredExtension) {
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    """
                    INSERT INTO extension (id, enabled, position, settings, secrets, library_ids, updated_at)
                    VALUES (?, ?, ?, ?::jsonb, ?::jsonb, ?, now())
                    ON CONFLICT (id) DO UPDATE SET enabled = EXCLUDED.enabled, position = EXCLUDED.position,
                        settings = EXCLUDED.settings, secrets = EXCLUDED.secrets, library_ids = EXCLUDED.library_ids,
                        updated_at = now()
                    """.trimIndent(),
                ).use { st ->
                    st.setString(1, state.id)
                    st.setBoolean(2, state.enabled)
                    st.setInt(3, state.position)
                    st.setString(4, json(state.settings))
                    st.setString(5, json(state.sealedSecrets))
                    st.setArray(6, state.libraryIds?.let { c.createArrayOf("bigint", it.toTypedArray()) })
                    st.executeUpdate()
                }
        }
    }

    fun delete(id: String) {
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM extension WHERE id = ?").use { statement ->
                statement.setString(1, id)
                statement.executeUpdate()
            }
        }
    }

    /** Writes an event and trims the add-on log to the last [MAX_EVENTS]. */
    fun event(
        id: String,
        level: String,
        text: EventText,
    ) {
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO extension_event (extension_id, level, message, code, params) VALUES (?, ?, ?, ?, ?::jsonb)",
                ).use { st ->
                    st.setString(1, id)
                    st.setString(2, level)
                    st.setString(3, text.message.take(MAX_MESSAGE))
                    st.setString(4, text.code)
                    st.setString(5, EventText.encode(text.params.mapValues { it.value.take(MAX_MESSAGE) }))
                    st.executeUpdate()
                }
            c
                .prepareStatement(
                    "DELETE FROM extension_event WHERE extension_id = ? AND id < " +
                        "(SELECT min(id) FROM (SELECT id FROM extension_event WHERE extension_id = ? ORDER BY id DESC LIMIT ?) x)",
                ).use { st ->
                    st.setString(1, id)
                    st.setString(2, id)
                    st.setInt(3, MAX_EVENTS)
                    st.executeUpdate()
                }
        }
    }

    /** Deletes the log of the add-on [id] only; the number of deleted entries. */
    fun clearEvents(id: String): Int =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM extension_event WHERE extension_id = ?").use { st ->
                st.setString(1, id)
                st.executeUpdate()
            }
        }

    fun events(
        id: String,
        limit: Int,
    ): List<ExtensionEvent> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT at, level, message, code, params FROM extension_event WHERE extension_id = ? ORDER BY id DESC LIMIT ?",
                ).use { st ->
                    st.setString(1, id)
                    st.setInt(2, limit)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toEvent(1)) } }
                }
        }

    /** The add-ons' last error (for the overview in the admin). */
    fun lastErrors(): Map<String, ExtensionEvent> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT DISTINCT ON (extension_id) extension_id, at, level, message, code, params FROM extension_event " +
                        "WHERE level = 'error' ORDER BY extension_id, id DESC",
                ).use { st ->
                    st.executeQuery().use { rs ->
                        buildMap {
                            while (rs.next()) {
                                put(rs.getString(1), rs.toEvent(2))
                            }
                        }
                    }
                }
        }

    /** Number of add-on errors since [since] (add-on state in the admin). */
    fun errorsSince(since: java.time.Instant): Map<String, Int> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT extension_id, count(*) FROM extension_event WHERE level = 'error' AND at >= ? GROUP BY extension_id",
                ).use { st ->
                    st.setTimestamp(1, java.sql.Timestamp.from(since))
                    st.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getInt(2)) } }
                }
        }

    /** Images from add-ons: add-on → (found, not found, last searched). */
    fun imageStats(): Map<String, ExtensionImageStats> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT provider, count(path), count(*) - count(path), max(looked_at) FROM item_remote_image GROUP BY provider",
                ).use { st ->
                    st.executeQuery().use { rs ->
                        buildMap {
                            while (rs.next()) {
                                put(
                                    rs.getString(1),
                                    ExtensionImageStats(rs.getInt(2), rs.getInt(3), rs.getTimestamp(4)?.toInstant()),
                                )
                            }
                        }
                    }
                }
        }

    /** An event from the columns at, level, message, code, params starting at [first]. */
    private fun ResultSet.toEvent(first: Int) =
        ExtensionEvent(
            getTimestamp(first).toInstant(),
            getString(first + 1),
            EventText(getString(first + 3), EventText.decode(getString(first + 4)), getString(first + 2)),
        )

    private fun ResultSet.toStored() =
        StoredExtension(
            id = getString("id"),
            enabled = getBoolean("enabled"),
            position = getInt("position"),
            settings = map(getString("settings")),
            sealedSecrets = map(getString("secrets")),
            libraryIds = getArray("library_ids")?.let { a -> (a.array as Array<*>).map { (it as Number).toLong() } },
            updatedAt = getTimestamp("updated_at")?.toInstant(),
        )

    private fun map(text: String): Map<String, String> =
        Json
            .parseToJsonElement(text)
            .jsonObject
            .mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
            .toMap()

    private fun json(values: Map<String, String>): String = JsonObject(values.mapValues { JsonPrimitive(it.value) }).toString()

    private companion object {
        const val MAX_EVENTS = 200
        const val MAX_MESSAGE = 2000
    }
}
