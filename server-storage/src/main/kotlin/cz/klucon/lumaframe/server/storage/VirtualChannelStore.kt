/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.ResultSet
import java.time.Instant
import javax.sql.DataSource

/** An own virtual channel: optionally limited to one library and one genre (key from item_genre). */
data class VirtualChannel(
    val id: Long,
    val name: String,
    val libraryId: Long?,
    val genre: String?,
    val createdAt: Instant,
)

/** A title the channel can broadcast: a film or video, or an episode with its series and number. */
data class VirtualEntry(
    val itemId: Long,
    val seriesId: Long?,
    val season: Int?,
    val episode: Int?,
    val durationMs: Long,
)

/** Virtual channels of the user and profile and the titles they broadcast. */
class VirtualChannelStore(
    private val dataSource: DataSource,
) {
    fun list(
        userId: Long,
        profileId: Long?,
    ): List<VirtualChannel> =
        dataSource.connection.use { c ->
            c.prepareStatement("$SELECT WHERE user_id = ? AND COALESCE(profile_id, 0) = ? ORDER BY name, id").use { st ->
                st.setLong(1, userId)
                st.setLong(2, profileId ?: 0)
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.channel()) } }
            }
        }

    fun get(
        userId: Long,
        profileId: Long?,
        id: Long,
    ): VirtualChannel? = list(userId, profileId).firstOrNull { it.id == id }

    /** A new channel; null = the profile already has [MAX_CHANNELS]. */
    fun add(
        userId: Long,
        profileId: Long?,
        name: String,
        libraryId: Long?,
        genre: String?,
    ): Long? {
        if (list(userId, profileId).size >= MAX_CHANNELS) return null
        return dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO virtual_channel (user_id, profile_id, name, library_id, genre) VALUES (?, ?, ?, ?, ?) RETURNING id",
                ).use { st ->
                    st.setLong(1, userId)
                    st.setObject(2, profileId, java.sql.Types.BIGINT)
                    st.setString(3, name)
                    st.setObject(4, libraryId, java.sql.Types.BIGINT)
                    st.setString(5, genre)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
                }
        }
    }

    fun remove(
        userId: Long,
        profileId: Long?,
        id: Long,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM virtual_channel WHERE id = ? AND user_id = ? AND COALESCE(profile_id, 0) = ?").use { st ->
                st.setLong(1, id)
                st.setLong(2, userId)
                st.setLong(3, profileId ?: 0)
                st.executeUpdate() > 0
            }
        }

    /**
     * Films, videos and episodes with a known length in [libraryIds]; with [genre] only titles of that genre (an episode
     * by its series). At most [MAX_ENTRIES], so a huge library does not make the programme slow.
     */
    fun entries(
        libraryIds: Collection<Long>,
        genre: String?,
    ): List<VirtualEntry> {
        if (libraryIds.isEmpty()) return emptyList()
        return dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT i.id, CASE WHEN i.kind = 'episode' THEN " +
                        "COALESCE(sr.id, CASE WHEN s.kind = 'series' THEN s.id END) END AS series, " +
                        "COALESCE(i.season_number, s.season_number), i.episode_number, " +
                        "(SELECT max((f.media_info->>'durationMs')::bigint) FROM media_file f WHERE f.item_id = i.id) AS ms " +
                        "FROM item i LEFT JOIN item s ON s.id = i.parent_id " +
                        "LEFT JOIN item sr ON sr.id = s.parent_id AND sr.kind = 'series' " +
                        "WHERE i.library_id = ANY (?) AND i.kind IN ('movie', 'episode', 'video') " +
                        "AND (CAST(? AS text) IS NULL OR EXISTS (SELECT 1 FROM item_genre g WHERE g.genre = ? " +
                        "AND g.item_id = CASE WHEN i.kind = 'episode' THEN COALESCE(sr.id, s.id) ELSE i.id END)) " +
                        "ORDER BY i.id LIMIT ?",
                ).use { st ->
                    st.setArray(1, c.createArrayOf("bigint", libraryIds.toTypedArray()))
                    st.setString(2, genre)
                    st.setString(3, genre)
                    st.setInt(4, MAX_ENTRIES)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                val ms = rs.getLong(5).takeUnless { rs.wasNull() }?.takeIf { it >= MIN_LENGTH_MS } ?: continue
                                val series = rs.getLong(2).takeUnless { rs.wasNull() }
                                val season = rs.getInt(3).takeUnless { rs.wasNull() }
                                val episode = rs.getInt(4).takeUnless { rs.wasNull() }
                                add(VirtualEntry(rs.getLong(1), series, season, episode, ms))
                            }
                        }
                    }
                }
        }
    }

    private fun ResultSet.channel() =
        VirtualChannel(
            getLong(1),
            getString(2),
            getLong(3).takeUnless { wasNull() },
            getString(4),
            getTimestamp(5).toInstant(),
        )

    companion object {
        const val MAX_CHANNELS = 20
        const val MAX_ENTRIES = 5000
        private const val MIN_LENGTH_MS = 60_000L
        private const val SELECT = "SELECT id, name, library_id, genre, created_at FROM virtual_channel"
    }
}
