/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import javax.sql.DataSource

/** A scene bookmark: a place in a film or an episode with a note; [fileId] = the version for the preview. */
data class SceneBookmark(
    val id: Long,
    val item: ItemSummary,
    val fileId: Long?,
    val positionMs: Long,
    val note: String,
    val createdAt: Instant,
)

/** Scene bookmarks of a user and profile, only from the libraries they may see. */
class SceneBookmarkStore(
    private val dataSource: DataSource,
) {
    /** Bookmarks of one title by position, or of all titles from the newest ([itemId] null, at most [limit]). */
    fun list(
        userId: Long,
        profileId: Long?,
        libraryIds: Collection<Long>,
        itemId: Long? = null,
        limit: Int = MAX_LIST,
    ): List<SceneBookmark> =
        dataSource.connection.use { c ->
            val order = if (itemId != null) "b.position_ms, b.id" else "b.created_at DESC, b.id DESC"
            c
                .prepareStatement(
                    "$SELECT WHERE b.user_id = ? AND COALESCE(b.profile_id, 0) = ? AND i.library_id = ANY (?) " +
                        "AND (?::bigint IS NULL OR b.item_id = ?) ORDER BY $order LIMIT ?",
                ).use { st ->
                    st.setLong(1, userId)
                    st.setLong(2, profileId ?: 0)
                    st.setArray(3, c.createArrayOf("bigint", libraryIds.toTypedArray()))
                    st.setObject(4, itemId, Types.BIGINT)
                    st.setObject(5, itemId, Types.BIGINT)
                    st.setInt(6, limit)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.bookmark()) } }
                }
        }

    /** A new bookmark; null = the title already has [MAX_PER_ITEM] bookmarks of this user and profile. */
    fun add(
        userId: Long,
        profileId: Long?,
        itemId: Long,
        fileId: Long?,
        positionMs: Long,
        note: String,
    ): Long? =
        dataSource.connection.use { c ->
            c.prepareStatement(INSERT).use { st ->
                st.setLong(1, userId)
                st.setObject(2, profileId, Types.BIGINT)
                st.setLong(3, itemId)
                st.setObject(4, fileId, Types.BIGINT)
                st.setLong(5, positionMs)
                st.setString(6, note)
                st.setLong(7, userId)
                st.setLong(8, profileId ?: 0)
                st.setLong(9, itemId)
                st.setInt(10, MAX_PER_ITEM)
                st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
            }
        }

    fun setNote(
        userId: Long,
        profileId: Long?,
        id: Long,
        note: String,
    ): Boolean = owned("UPDATE scene_bookmark SET note = ?", userId, profileId, id, note)

    fun delete(
        userId: Long,
        profileId: Long?,
        id: Long,
    ): Boolean = owned("DELETE FROM scene_bookmark", userId, profileId, id, null)

    private fun owned(
        sql: String,
        userId: Long,
        profileId: Long?,
        id: Long,
        note: String?,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("$sql WHERE id = ? AND user_id = ? AND COALESCE(profile_id, 0) = ?").use { st ->
                var n = 1
                if (note != null) st.setString(n++, note)
                st.setLong(n++, id)
                st.setLong(n++, userId)
                st.setLong(n, profileId ?: 0)
                st.executeUpdate() > 0
            }
        }

    private fun ResultSet.bookmark() =
        SceneBookmark(
            getLong("bookmark_id"),
            toSummary(),
            getLong("bookmark_file").takeUnless { wasNull() },
            getLong("bookmark_position"),
            getString("bookmark_note"),
            getTimestamp("bookmark_at").toInstant(),
        )

    companion object {
        const val MAX_PER_ITEM = 100
        const val MAX_LIST = 500
        private val SELECT =
            "SELECT b.id AS bookmark_id, b.file_id AS bookmark_file, b.position_ms AS bookmark_position, " +
                "b.note AS bookmark_note, b.created_at AS bookmark_at, " + ITEM_SUMMARY_SQL.removePrefix("SELECT ") +
                " JOIN scene_bookmark b ON b.item_id = i.id"
        private const val INSERT =
            "INSERT INTO scene_bookmark (user_id, profile_id, item_id, file_id, position_ms, note) " +
                "SELECT ?, ?, ?, ?, ?, ? WHERE (SELECT count(*) FROM scene_bookmark " +
                "WHERE user_id = ? AND COALESCE(profile_id, 0) = ? AND item_id = ?) < ? RETURNING id"
    }
}
