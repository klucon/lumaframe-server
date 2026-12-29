/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.ResultSet
import java.time.Instant
import javax.sql.DataSource

/** A display board: [slides] = a JSON array checked by the API, [seconds] = the default time of a slide. */
data class DisplayBoard(
    val id: Long,
    val name: String,
    val slides: String,
    val seconds: Int,
    val updatedAt: Instant,
)

class DisplayBoardStore(
    private val dataSource: DataSource,
) {
    fun list(): List<DisplayBoard> =
        dataSource.connection.use { c ->
            c.prepareStatement("$SELECT ORDER BY lower(name), id").use { st ->
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.board()) } }
            }
        }

    fun get(id: Long): DisplayBoard? =
        dataSource.connection.use { c ->
            c.prepareStatement("$SELECT WHERE id = ?").use { st ->
                st.setLong(1, id)
                st.executeQuery().use { rs -> if (rs.next()) rs.board() else null }
            }
        }

    fun create(
        name: String,
        slides: String,
        seconds: Int,
    ): DisplayBoard =
        dataSource.connection
            .use { c ->
                c.prepareStatement("INSERT INTO display_board (name, slides, seconds) VALUES (?, ?::jsonb, ?) RETURNING id").use { st ->
                    st.setString(1, name)
                    st.setString(2, slides)
                    st.setInt(3, seconds)
                    st.executeQuery().use { rs ->
                        rs.next()
                        rs.getLong(1)
                    }
                }
            }.let { checkNotNull(get(it)) }

    fun update(
        id: Long,
        name: String,
        slides: String,
        seconds: Int,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement(UPDATE).use { st ->
                st.setString(1, name)
                st.setString(2, slides)
                st.setInt(3, seconds)
                st.setLong(4, id)
                st.executeUpdate() > 0
            }
        }

    fun delete(id: Long): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM display_board WHERE id = ?").use { st ->
                st.setLong(1, id)
                st.executeUpdate() > 0
            }
        }

    private fun ResultSet.board() = DisplayBoard(getLong(1), getString(2), getString(3), getInt(4), getTimestamp(5).toInstant())

    private companion object {
        const val SELECT = "SELECT id, name, slides::text, seconds, updated_at FROM display_board"
        const val UPDATE = "UPDATE display_board SET name = ?, slides = ?::jsonb, seconds = ?, updated_at = now() WHERE id = ?"
    }
}
