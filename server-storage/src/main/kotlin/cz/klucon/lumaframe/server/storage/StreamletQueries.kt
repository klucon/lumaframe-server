/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import javax.sql.DataSource

/**
 * Queries for the Library and watch sync in Streamlet: the user's lists (in progress, watched – episodes
 * grouped under the series) and item lookup by TMDB/IMDb and by season and episode number.
 */
class StreamletQueries(
    private val dataSource: DataSource,
) {
    /** Items in progress ([played] = false) or watched ([played] = true), newest first. */
    fun userList(
        userId: Long,
        profileId: Long?,
        libraryIds: Collection<Long>,
        played: Boolean,
        kinds: Collection<String>,
        offset: Int,
        limit: Int,
    ): List<ItemSummary> {
        if (libraryIds.isEmpty() || kinds.isEmpty()) return emptyList()
        val state = if (played) "d.played" else "d.position_ms > 0 AND NOT d.played"
        return dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "$ITEM_SUMMARY_SQL JOIN (SELECT CASE WHEN e.kind = 'episode' THEN " +
                        "(CASE WHEN p.kind = 'series' THEN p.id ELSE gp.id END) " +
                        "WHEN e.kind = 'season' THEN p.id ELSE e.id END AS top_id, " +
                        "max(d.last_played_at) AS at FROM user_item_data d JOIN item e ON e.id = d.item_id " +
                        "LEFT JOIN item p ON p.id = e.parent_id LEFT JOIN item gp ON gp.id = p.parent_id " +
                        "WHERE d.user_id = ? AND COALESCE(d.profile_id, 0) = ? AND $state AND e.library_id = ANY (?) " +
                        "GROUP BY 1) t ON t.top_id = i.id WHERE i.kind = ANY (?) ORDER BY t.at DESC, i.id OFFSET ? LIMIT ?",
                ).use { st ->
                    st.setLong(1, userId)
                    st.setLong(2, profileId ?: 0)
                    st.setArray(3, c.createArrayOf("bigint", libraryIds.toTypedArray()))
                    st.setArray(4, c.createArrayOf("text", kinds.toTypedArray()))
                    st.setInt(5, offset)
                    st.setInt(6, limit)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSummary()) } }
                }
        }
    }

    /** An item of the kinds [kinds] with an external id ([provider] = imdb/tmdb) in the visible libraries. */
    fun byExternalId(
        libraryIds: Collection<Long>,
        kinds: Collection<String>,
        provider: String,
        value: String,
    ): Long? {
        if (libraryIds.isEmpty()) return null
        return dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT i.id FROM external_id x JOIN item i ON i.id = x.item_id WHERE x.provider = ? AND x.value = ? " +
                        "AND i.kind = ANY (?) AND i.library_id = ANY (?) ORDER BY i.id LIMIT 1",
                ).use { st ->
                    st.setString(1, provider)
                    st.setString(2, value)
                    st.setArray(3, c.createArrayOf("text", kinds.toTypedArray()))
                    st.setArray(4, c.createArrayOf("bigint", libraryIds.toTypedArray()))
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
                }
        }
    }

    /** An item by title (and year, if known) – a fallback when Streamlet does not know the TMDB/IMDb id. */
    fun byTitle(
        libraryIds: Collection<Long>,
        kinds: Collection<String>,
        title: String,
        year: Int?,
    ): Long? {
        if (libraryIds.isEmpty()) return null
        return dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT i.id FROM item i WHERE i.kind = ANY (?) AND i.library_id = ANY (?) " +
                        "AND (lower(i.title) = lower(?) OR lower(i.original_title) = lower(?)) " +
                        "AND (CAST(? AS int) IS NULL OR i.year = ?) ORDER BY i.id LIMIT 1",
                ).use { st ->
                    st.setArray(1, c.createArrayOf("text", kinds.toTypedArray()))
                    st.setArray(2, c.createArrayOf("bigint", libraryIds.toTypedArray()))
                    st.setString(3, title)
                    st.setString(4, title)
                    st.setObject(5, year)
                    st.setObject(6, year)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
                }
        }
    }

    /**
     * Items by exact title (or original title) and year, if known – at most [limit] ids. Used where an ambiguous title
     * must not match (live TV programme ↔ library, #440/#443): the caller asks for two and accepts only a single hit.
     */
    fun idsByTitle(
        libraryIds: Collection<Long>,
        kinds: Collection<String>,
        title: String,
        year: Int?,
        limit: Int,
    ): List<Long> {
        if (libraryIds.isEmpty() || title.isBlank()) return emptyList()
        return dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT i.id FROM item i WHERE i.kind = ANY (?) AND i.library_id = ANY (?) " +
                        "AND (lower(i.title) = lower(?) OR lower(i.original_title) = lower(?)) " +
                        "AND (CAST(? AS int) IS NULL OR i.year = ?) ORDER BY i.id LIMIT ?",
                ).use { st ->
                    st.setArray(1, c.createArrayOf("text", kinds.toTypedArray()))
                    st.setArray(2, c.createArrayOf("bigint", libraryIds.toTypedArray()))
                    st.setString(3, title.trim())
                    st.setString(4, title.trim())
                    st.setObject(5, year)
                    st.setObject(6, year)
                    st.setInt(7, limit)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
                }
        }
    }

    /** A season ([episode] = null) or a series episode by numbers. */
    fun child(
        seriesId: Long,
        season: Int,
        episode: Int?,
    ): Long? =
        dataSource.connection.use { c ->
            val sql =
                if (episode == null) {
                    "SELECT i.id FROM item i WHERE i.kind = 'season' AND i.parent_id = ? AND i.season_number = ? ORDER BY i.id LIMIT 1"
                } else {
                    // Numbers as in the listing (a manual episode assignment wins over the numbers from the file).
                    "SELECT i.id FROM item i LEFT JOIN item p ON p.id = i.parent_id LEFT JOIN episode_mapping em ON em.item_id = i.id " +
                        "WHERE i.kind = 'episode' AND (i.parent_id = ? OR p.parent_id = ?) " +
                        "AND COALESCE(em.season, i.season_number) = ? AND COALESCE(em.episode, i.episode_number) = ? ORDER BY i.id LIMIT 1"
                }
            c.prepareStatement(sql).use { st ->
                st.setLong(1, seriesId)
                if (episode == null) {
                    st.setInt(2, season)
                } else {
                    st.setLong(2, seriesId)
                    st.setInt(3, season)
                    st.setInt(4, episode)
                }
                st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
            }
        }
}
