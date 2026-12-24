/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.ResultSet
import java.time.Instant
import javax.sql.DataSource

/** The watch state of an item for the account and profile (null = the main profile). */
data class UserItemData(
    val itemId: Long,
    val positionMs: Long,
    val durationMs: Long?,
    val played: Boolean,
    val playCount: Int,
    val lastPlayedAt: Instant,
)

/**
 * Position and watched state – per profile, so a kids profile has its own "Continue watching".
 * A position beyond [FINISHED] of the duration means finished: watched, the position resets, play count +1.
 */
class UserDataStore(
    private val dataSource: DataSource,
) {
    fun get(
        userId: Long,
        profileId: Long?,
        itemId: Long,
    ): UserItemData? =
        dataSource.connection.use { c ->
            c.prepareStatement("$SELECT WHERE user_id = ? AND COALESCE(profile_id, 0) = ? AND item_id = ?").use { st ->
                st.setLong(1, userId)
                st.setLong(2, profileId ?: 0)
                st.setLong(3, itemId)
                st.executeQuery().use { rs -> if (rs.next()) rs.toData() else null }
            }
        }

    /** The watch state of several items at once (season episodes in the detail). */
    fun getMany(
        userId: Long,
        profileId: Long?,
        itemIds: Collection<Long>,
    ): Map<Long, UserItemData> {
        if (itemIds.isEmpty()) return emptyMap()
        return dataSource.connection.use { c ->
            c.prepareStatement("$SELECT WHERE user_id = ? AND COALESCE(profile_id, 0) = ? AND item_id = ANY (?)").use { st ->
                st.setLong(1, userId)
                st.setLong(2, profileId ?: 0)
                st.setArray(3, c.createArrayOf("bigint", itemIds.toTypedArray()))
                st.executeQuery().use { rs -> buildMap { while (rs.next()) rs.toData().let { put(it.itemId, it) } } }
            }
        }
    }

    fun saveProgress(
        userId: Long,
        profileId: Long?,
        itemId: Long,
        positionMs: Long,
        durationMs: Long?,
    ): UserItemData {
        val finished = durationMs != null && durationMs > 0 && positionMs >= durationMs * FINISHED
        return upsert(userId, profileId, itemId, if (finished) 0 else positionMs.coerceAtLeast(0), durationMs, if (finished) true else null)
    }

    /** Manual marking: watched (position 0) or unwatched. */
    fun setPlayed(
        userId: Long,
        profileId: Long?,
        itemId: Long,
        played: Boolean,
    ): UserItemData = upsert(userId, profileId, itemId, 0, null, played)

    /** [played] null = unchanged (in progress), true = finished (+1 play, only on the transition), false = remove. */
    private fun upsert(
        userId: Long,
        profileId: Long?,
        itemId: Long,
        positionMs: Long,
        durationMs: Long?,
        played: Boolean?,
    ): UserItemData =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    """
                    INSERT INTO user_item_data (user_id, profile_id, item_id, position_ms, duration_ms, played, play_count)
                    VALUES (?, ?, ?, ?, ?, COALESCE(CAST(? AS boolean), FALSE), CASE WHEN CAST(? AS boolean) THEN 1 ELSE 0 END)
                    ON CONFLICT (user_id, (COALESCE(profile_id, 0)), item_id) DO UPDATE SET
                        position_ms = EXCLUDED.position_ms,
                        duration_ms = COALESCE(EXCLUDED.duration_ms, user_item_data.duration_ms),
                        played = COALESCE(CAST(? AS boolean), user_item_data.played),
                        play_count = user_item_data.play_count +
                            CASE WHEN CAST(? AS boolean) AND (NOT user_item_data.played OR user_item_data.position_ms > 0) THEN 1 ELSE 0 END,
                        last_played_at = now()
                    RETURNING item_id, position_ms, duration_ms, played, play_count, last_played_at
                    """.trimIndent(),
                ).use { st ->
                    st.setLong(1, userId)
                    if (profileId == null) st.setNull(2, java.sql.Types.BIGINT) else st.setLong(2, profileId)
                    st.setLong(3, itemId)
                    st.setLong(4, positionMs)
                    if (durationMs == null) st.setNull(5, java.sql.Types.BIGINT) else st.setLong(5, durationMs)
                    for (i in 6..9) if (played == null) st.setNull(i, java.sql.Types.BOOLEAN) else st.setBoolean(i, played)
                    st.executeQuery().use { rs -> rs.next().let { rs.toData() } }
                }
        }

    private fun ResultSet.toData() =
        UserItemData(
            itemId = getLong("item_id"),
            positionMs = getLong("position_ms"),
            durationMs = getLong("duration_ms").takeUnless { wasNull() },
            played = getBoolean("played"),
            playCount = getInt("play_count"),
            lastPlayedAt = getTimestamp("last_played_at").toInstant(),
        )

    companion object {
        /** The share of the duration from which an item counts as finished (end credits do not count). */
        const val FINISHED = 0.9
        private const val SELECT = "SELECT item_id, position_ms, duration_ms, played, play_count, last_played_at FROM user_item_data"
    }
}
