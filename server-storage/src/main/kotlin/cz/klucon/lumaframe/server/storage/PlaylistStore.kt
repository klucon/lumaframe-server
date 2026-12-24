/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import javax.sql.DataSource

/** A playlist of the user and profile: name, item count and the last change time. */
data class Playlist(
    val id: Long,
    val name: String,
    val count: Int,
    val updatedAt: java.time.Instant,
)

/** Playlists: custom track lists of the user and profile; the item order is fixed (position). */
class PlaylistStore(
    private val dataSource: DataSource,
) {
    /** Playlists of the user and profile, most recently changed first. */
    fun list(
        userId: Long,
        profileId: Long?,
    ): List<Playlist> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT p.id, p.name, (SELECT count(*) FROM playlist_item pi WHERE pi.playlist_id = p.id), p.updated_at " +
                        "FROM playlist p WHERE p.user_id = ? AND COALESCE(p.profile_id, 0) = ? ORDER BY p.updated_at DESC, p.id",
                ).use { st ->
                    st.setLong(1, userId)
                    st.setLong(2, profileId ?: 0)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    Playlist(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getTimestamp(4).toInstant()),
                                )
                            }
                        }
                    }
                }
        }

    /** The owner's playlist, or null. */
    fun get(
        userId: Long,
        profileId: Long?,
        id: Long,
    ): Playlist? = list(userId, profileId).firstOrNull { it.id == id }

    /** A new playlist; null = too many playlists. */
    fun create(
        userId: Long,
        profileId: Long?,
        name: String,
    ): Long? =
        dataSource.connection.use { c ->
            if (count(c, userId) >= MAX_PLAYLISTS) return null
            c.prepareStatement("INSERT INTO playlist (user_id, profile_id, name) VALUES (?, ?, ?) RETURNING id").use { st ->
                st.setLong(1, userId)
                st.setObject(2, profileId, java.sql.Types.BIGINT)
                st.setString(3, name)
                st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
            }
        }

    /** Renames a playlist; false = not the owner's. */
    fun rename(
        userId: Long,
        profileId: Long?,
        id: Long,
        name: String,
    ): Boolean =
        update(
            "UPDATE playlist SET name = ?, updated_at = now() WHERE id = ? AND user_id = ? AND COALESCE(profile_id, 0) = ?",
            name,
            id,
            userId,
            profileId,
        )

    /** Deletes a playlist; false = not the owner's. */
    fun delete(
        userId: Long,
        profileId: Long?,
        id: Long,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM playlist WHERE id = ? AND user_id = ? AND COALESCE(profile_id, 0) = ?").use { st ->
                st.setLong(1, id)
                st.setLong(2, userId)
                st.setLong(3, profileId ?: 0)
                st.executeUpdate() > 0
            }
        }

    /** Playlist items in order, only from the libraries [libraryIds]. */
    fun items(
        id: Long,
        libraryIds: Collection<Long>,
    ): List<ItemSummary> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "$ITEM_SUMMARY_SQL JOIN playlist_item pi ON pi.item_id = i.id WHERE pi.playlist_id = ? " +
                        "AND i.library_id = ANY (?) ORDER BY pi.position",
                ).use { st ->
                    st.setLong(1, id)
                    st.setArray(2, c.createArrayOf("bigint", libraryIds.toTypedArray()))
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSummary()) } }
                }
        }

    /** Adds items to the end of the playlist; returns the new count, or null (too many items). */
    fun add(
        id: Long,
        itemIds: List<Long>,
    ): Int? =
        // A list lock: concurrent additions do not get the same position.
        dataSource.inTransaction { c ->
            lock(c, id)
            val (next, count) = nextPosition(c, id)
            if (count + itemIds.size > MAX_ITEMS) return null
            c.prepareStatement("INSERT INTO playlist_item (playlist_id, position, item_id) VALUES (?, ?, ?)").use { st ->
                itemIds.forEachIndexed { index, item ->
                    st.setLong(1, id)
                    st.setInt(2, next + index)
                    st.setLong(THIRD, item)
                    st.addBatch()
                }
                st.executeBatch()
            }
            touch(c, id)
            count + itemIds.size
        }

    private fun nextPosition(
        c: Connection,
        id: Long,
    ): Pair<Int, Int> =
        c.prepareStatement(NEXT_POSITION_SQL).use { st ->
            st.setLong(1, id)
            st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) to rs.getInt(2) else 0 to 0 }
        }

    /** Removes the item at [index] (position in the list from 0); the others shift. */
    fun remove(
        id: Long,
        index: Int,
    ): Boolean =
        dataSource.inTransaction { c ->
            lock(c, id)
            val position =
                c.prepareStatement(POSITION_AT_SQL).use { st ->
                    st.setLong(1, id)
                    st.setInt(2, index)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else null }
                } ?: return false
            c.prepareStatement("DELETE FROM playlist_item WHERE playlist_id = ? AND position = ?").use { st ->
                st.setLong(1, id)
                st.setInt(2, position)
                st.executeUpdate()
            }
            touch(c, id)
            true
        }

    private fun lock(
        c: Connection,
        id: Long,
    ) = c.prepareStatement("SELECT 1 FROM playlist WHERE id = ? FOR UPDATE").use { st ->
        st.setLong(1, id)
        st.executeQuery().close()
    }

    private fun touch(
        c: Connection,
        id: Long,
    ) = c.prepareStatement("UPDATE playlist SET updated_at = now() WHERE id = ?").use { st ->
        st.setLong(1, id)
        st.executeUpdate()
    }

    private fun count(
        c: Connection,
        userId: Long,
    ): Int =
        c.prepareStatement("SELECT count(*) FROM playlist WHERE user_id = ?").use { st ->
            st.setLong(1, userId)
            st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    private fun update(
        sql: String,
        name: String,
        id: Long,
        userId: Long,
        profileId: Long?,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement(sql).use { st ->
                st.setString(1, name)
                st.setLong(2, id)
                st.setLong(THIRD, userId)
                st.setLong(FOURTH, profileId ?: 0)
                st.executeUpdate() > 0
            }
        }

    private companion object {
        const val NEXT_POSITION_SQL = "SELECT COALESCE(max(position), -1) + 1, count(*) FROM playlist_item WHERE playlist_id = ?"
        const val POSITION_AT_SQL = "SELECT position FROM playlist_item WHERE playlist_id = ? ORDER BY position OFFSET ? LIMIT 1"
        const val MAX_PLAYLISTS = 200
        const val MAX_ITEMS = 5000
        const val THIRD = 3
        const val FOURTH = 4
    }
}
