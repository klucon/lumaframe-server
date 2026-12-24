/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import javax.sql.DataSource

/** Favourites / My list: library items and live TV channels of the user and profile. */
class FavoriteStore(
    private val dataSource: DataSource,
) {
    /** Adds or removes a favourite ([column] = item_id | station_id); false = the target does not exist. */
    private fun set(
        column: String,
        userId: Long,
        profileId: Long?,
        id: Long,
        favorite: Boolean,
    ): Boolean =
        dataSource.connection.use { c ->
            val sql =
                if (favorite) {
                    "INSERT INTO favorite (user_id, profile_id, $column) VALUES (?, ?, ?) ON CONFLICT DO NOTHING"
                } else {
                    "DELETE FROM favorite WHERE user_id = ? AND COALESCE(profile_id, 0) = COALESCE(?, 0) AND $column = ?"
                }
            c.prepareStatement(sql).use { st ->
                st.setLong(1, userId)
                st.setObject(2, profileId, java.sql.Types.BIGINT)
                st.setLong(3, id)
                // A non-existent item/channel = a foreign key violation.
                runCatching { st.executeUpdate() }.isSuccess
            }
        }

    fun setItem(
        userId: Long,
        profileId: Long?,
        itemId: Long,
        favorite: Boolean,
    ) = set("item_id", userId, profileId, itemId, favorite)

    fun setStation(
        userId: Long,
        profileId: Long?,
        stationId: Long,
        favorite: Boolean,
    ) = set("station_id", userId, profileId, stationId, favorite)

    /** Favourite items from the libraries [libraryIds], newest first. */
    fun items(
        userId: Long,
        profileId: Long?,
        libraryIds: Collection<Long>,
    ): List<ItemSummary> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "$ITEM_SUMMARY_SQL JOIN favorite f ON f.item_id = i.id WHERE f.user_id = ? AND COALESCE(f.profile_id, 0) = ? " +
                        "AND i.library_id = ANY (?) ORDER BY f.created_at DESC",
                ).use { st ->
                    st.setLong(1, userId)
                    st.setLong(2, profileId ?: 0)
                    st.setArray(3, c.createArrayOf("bigint", libraryIds.toTypedArray()))
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSummary()) } }
                }
        }

    /** IDs of favourite items (detail, seasons). */
    fun itemIds(
        userId: Long,
        profileId: Long?,
    ): Set<Long> = ids("item_id", userId, profileId)

    /** IDs of favourite live TV channels. */
    fun stationIds(
        userId: Long,
        profileId: Long?,
    ): Set<Long> = ids("station_id", userId, profileId)

    private fun ids(
        column: String,
        userId: Long,
        profileId: Long?,
    ): Set<Long> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT $column FROM favorite WHERE user_id = ? AND COALESCE(profile_id, 0) = ? AND $column IS NOT NULL",
                ).use { st ->
                    st.setLong(1, userId)
                    st.setLong(2, profileId ?: 0)
                    st.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getLong(1)) } }
                }
        }
}
