/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import javax.sql.DataSource

/** A genre the viewer watches: key, label in the library and how many watched titles carry it. */
data class WatchedGenre(
    val genre: String,
    val label: String,
    val count: Int,
)

/**
 * "What is worth watching today?": the viewer's genres from the watch history (last year), unwatched titles in
 * their libraries ranked by those genres and freshness, and the channels they watch most. No ratings, no guessing:
 * only data the server already has.
 */
class TodayQueries(
    private val dataSource: DataSource,
) {
    /** Genres of the titles the viewer finished or started in the last year (an episode counts for its series). */
    fun genres(
        userId: Long,
        profileId: Long?,
        limit: Int,
    ): List<WatchedGenre> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT g.genre, max(g.label), count(DISTINCT g.item_id) FROM user_item_data d JOIN item e ON e.id = d.item_id " +
                        "LEFT JOIN item p ON p.id = e.parent_id LEFT JOIN item gp ON gp.id = p.parent_id " +
                        "JOIN item_genre g ON g.item_id = CASE WHEN e.kind = 'episode' THEN " +
                        "(CASE WHEN p.kind = 'series' THEN p.id ELSE gp.id END) ELSE e.id END " +
                        "WHERE d.user_id = ? AND COALESCE(d.profile_id, 0) = ? AND (d.played OR d.position_ms > 0) " +
                        "AND d.last_played_at > now() - interval '365 days' GROUP BY g.genre ORDER BY 3 DESC, 1 LIMIT ?",
                ).use { st ->
                    st.setLong(1, userId)
                    st.setLong(2, profileId ?: 0)
                    st.setInt(3, limit)
                    st.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(WatchedGenre(rs.getString(1), rs.getString(2), rs.getInt(3))) }
                    }
                }
        }

    /**
     * Films and series the viewer has not started (a series with no watched episode), best first: each of [genres]
     * counts [GENRE_WEIGHT], an addition in the last 30 days [FRESH_WEIGHT]. Ties rotate daily, so the row changes.
     */
    fun picks(
        userId: Long,
        profileId: Long?,
        libraryIds: Collection<Long>,
        genres: Collection<String>,
        limit: Int,
    ): List<Long> {
        if (libraryIds.isEmpty()) return emptyList()
        return dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT i.id FROM item i WHERE i.kind IN ('movie', 'series') AND i.library_id = ANY (?) " +
                        "AND NOT EXISTS (SELECT 1 FROM user_item_data d WHERE d.item_id = i.id AND d.user_id = ? " +
                        "AND COALESCE(d.profile_id, 0) = ?) " +
                        "AND NOT EXISTS (SELECT 1 FROM user_item_data d JOIN item e ON e.id = d.item_id " +
                        "LEFT JOIN item p ON p.id = e.parent_id WHERE i.kind = 'series' AND d.user_id = ? " +
                        "AND COALESCE(d.profile_id, 0) = ? AND (e.parent_id = i.id OR p.parent_id = i.id)) " +
                        "ORDER BY (SELECT count(*) FROM item_genre g WHERE g.item_id = i.id AND g.genre = ANY (?)) * $GENRE_WEIGHT " +
                        "+ CASE WHEN i.added_at > now() - interval '30 days' THEN $FRESH_WEIGHT ELSE 0 END DESC, " +
                        "md5(i.id::text || current_date::text) LIMIT ?",
                ).use { st ->
                    st.setArray(1, c.createArrayOf("bigint", libraryIds.toTypedArray()))
                    st.setLong(2, userId)
                    st.setLong(3, profileId ?: 0)
                    st.setLong(4, userId)
                    st.setLong(5, profileId ?: 0)
                    st.setArray(6, c.createArrayOf("text", genres.toTypedArray()))
                    st.setInt(7, limit)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
                }
        }
    }

    /** The channels the viewer watched longest in the last 60 days. */
    fun stations(
        userId: Long,
        profileId: Long?,
        limit: Int,
    ): List<Long> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT station_id FROM live_watch_history WHERE user_id = ? AND COALESCE(profile_id, 0) = ? " +
                        "AND station_id IS NOT NULL AND started_at > now() - interval '60 days' " +
                        "GROUP BY station_id ORDER BY sum(watched_ms) DESC LIMIT ?",
                ).use { st ->
                    st.setLong(1, userId)
                    st.setLong(2, profileId ?: 0)
                    st.setInt(3, limit)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
                }
        }

    private companion object {
        const val GENRE_WEIGHT = 10
        const val FRESH_WEIGHT = 5
    }
}
