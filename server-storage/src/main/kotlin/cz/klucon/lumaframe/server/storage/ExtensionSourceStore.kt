/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.ResultSet
import java.time.Instant
import javax.sql.DataSource

/** A stored add-on source (catalog) with its last downloaded content. */
data class StoredSource(
    val id: Long,
    val url: String,
    val name: String?,
    /** The last valid catalog content (JSON); null = not downloaded yet. */
    val content: String?,
    val fetchedAt: Instant?,
    val error: String?,
)

/** External add-on sources. */
class ExtensionSourceStore(
    private val dataSource: DataSource,
) {
    fun all(): List<StoredSource> =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT * FROM extension_source ORDER BY added_at, id").use { st ->
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSource()) } }
            }
        }

    fun get(id: Long): StoredSource? = all().firstOrNull { it.id == id }

    /** Adds a source; null = the address is already among the sources. */
    fun add(url: String): StoredSource? =
        dataSource.connection.use { c ->
            c.prepareStatement("INSERT INTO extension_source (url) VALUES (?) ON CONFLICT (url) DO NOTHING RETURNING *").use { st ->
                st.setString(1, url)
                st.executeQuery().use { rs -> if (rs.next()) rs.toSource() else null }
            }
        }

    /** A download result: valid content (and the catalog name), or an error (the last valid content stays). */
    fun fetched(
        id: Long,
        name: String?,
        content: String?,
        error: String?,
    ) {
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "UPDATE extension_source SET name = COALESCE(?, name), content = COALESCE(?, content), " +
                        "fetched_at = now(), error = ? WHERE id = ?",
                ).use { st ->
                    st.setString(1, name)
                    st.setString(2, content)
                    st.setString(3, error?.take(MAX_ERROR))
                    st.setLong(4, id)
                    st.executeUpdate()
                }
        }
    }

    fun remove(id: Long): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM extension_source WHERE id = ?").use { st ->
                st.setLong(1, id)
                st.executeUpdate() > 0
            }
        }

    private fun ResultSet.toSource() =
        StoredSource(
            getLong("id"),
            getString("url"),
            getString("name"),
            getString("content"),
            getTimestamp("fetched_at")?.toInstant(),
            getString("error"),
        )

    private companion object {
        const val MAX_ERROR = 1000
    }
}
