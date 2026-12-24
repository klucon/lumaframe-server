/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import javax.sql.DataSource

/** The next episode of a series for an account / profile. */
data class NextEpisode(
    val episode: ItemSummary,
    val seriesId: Long,
    val seriesTitle: String,
    /** An episode in progress: the position to resume from; 0 = from the start. */
    val positionMs: Long,
)

/**
 * Next up: for series the account / profile follows, the episode after the last watched one (order season → episode,
 * specials at the end). The "Next up" row skips episodes in progress – they are in Continue watching.
 */
class NextUpQueries(
    private val dataSource: DataSource,
) {
    /** Next episodes of followed series, from the most recently watched. */
    fun nextUp(
        userId: Long,
        profileId: Long?,
        libraries: Collection<Long>,
        limit: Int,
    ): List<NextEpisode> =
        dataSource.connection.use { c ->
            activeSeries(c, userId, profileId, libraries)
                .asSequence()
                .mapNotNull { next(c, userId, profileId, it, includeInProgress = false) }
                .take(limit)
                .toList()
        }

    /** What to play for a series: the episode in progress, else the next after the last watched, else the first unwatched / first. */
    fun forSeries(
        userId: Long,
        profileId: Long?,
        seriesId: Long,
    ): NextEpisode? = dataSource.connection.use { c -> next(c, userId, profileId, seriesId, includeInProgress = true) }

    private fun activeSeries(
        c: Connection,
        userId: Long,
        profileId: Long?,
        libraries: Collection<Long>,
    ): List<Long> =
        c
            .prepareStatement(
                """
                SELECT COALESCE(s.parent_id, e.parent_id) AS series_id, max(d.last_played_at) AS last
                FROM user_item_data d
                JOIN item e ON e.id = d.item_id AND e.kind = 'episode'
                LEFT JOIN item s ON s.id = e.parent_id AND s.kind = 'season'
                WHERE d.user_id = ? AND COALESCE(d.profile_id, 0) = ? AND e.library_id = ANY (?)
                GROUP BY 1 ORDER BY last DESC LIMIT ?
                """.trimIndent(),
            ).use { st ->
                st.setLong(1, userId)
                st.setLong(2, profileId ?: 0)
                st.setArray(3, c.createArrayOf("bigint", libraries.toTypedArray()))
                st.setInt(4, MAX_SERIES)
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
            }

    private data class Ep(
        val id: Long,
        val played: Boolean,
        val positionMs: Long,
        val lastPlayed: java.sql.Timestamp?,
    )

    private fun next(
        c: Connection,
        userId: Long,
        profileId: Long?,
        seriesId: Long,
        includeInProgress: Boolean,
    ): NextEpisode? {
        val chosen = choose(episodes(c, userId, profileId, seriesId), includeInProgress) ?: return null
        return QueueQueries.ordered(c, listOf(chosen.id)).firstOrNull()?.let {
            NextEpisode(it, seriesId, title(c, seriesId), if (chosen.played) 0 else chosen.positionMs)
        }
    }

    /**
     * The episode in progress (last watched, unfinished) – play it for a series, skip it in the Next up row
     * (it is in Continue watching); otherwise the episode after the last watched; for a series possibly the first unwatched
     * or first episode.
     */
    private fun choose(
        eps: List<Ep>,
        includeInProgress: Boolean,
    ): Ep? {
        val latest = eps.filter { it.lastPlayed != null }.maxByOrNull { it.lastPlayed!! }
        val inProgress = latest?.takeIf { !it.played && it.positionMs > 0 }
        val afterLast = eps.drop(eps.indexOfLast { it.played } + 1).firstOrNull { !it.played }
        return when {
            eps.isEmpty() -> null
            inProgress != null -> inProgress.takeIf { includeInProgress }
            afterLast != null -> afterLast
            includeInProgress -> eps.firstOrNull { !it.played } ?: eps.first()
            else -> null
        }
    }

    /**
     * Series episodes in order (season → episode, specials at the end) with the account / profile watch state.
     * Episodes directly under the series
     * and under its seasons through `parent_id IN (…)`: a condition with OR across a join did not use the index (~4× faster).
     */
    private fun episodes(
        c: Connection,
        userId: Long,
        profileId: Long?,
        seriesId: Long,
    ): List<Ep> =
        c
            .prepareStatement(
                """
                SELECT e.id, COALESCE(d.played, false) AS played, COALESCE(d.position_ms, 0) AS position_ms, d.last_played_at
                FROM item e LEFT JOIN item s ON s.id = e.parent_id AND s.kind = 'season'
                LEFT JOIN user_item_data d ON d.item_id = e.id AND d.user_id = ? AND COALESCE(d.profile_id, 0) = ?
                WHERE e.kind = 'episode'
                  AND e.parent_id IN (SELECT ?::bigint UNION ALL SELECT id FROM item WHERE parent_id = ? AND kind = 'season')
                  AND EXISTS (SELECT 1 FROM media_file m WHERE m.item_id = e.id)
                ORDER BY COALESCE(e.season_number, s.season_number) = 0, COALESCE(e.season_number, s.season_number) NULLS LAST,
                  e.episode_number NULLS LAST, e.id
                """.trimIndent(),
            ).use { st ->
                st.setLong(1, userId)
                st.setLong(2, profileId ?: 0)
                st.setLong(3, seriesId)
                st.setLong(4, seriesId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                Ep(rs.getLong("id"), rs.getBoolean("played"), rs.getLong("position_ms"), rs.getTimestamp("last_played_at")),
                            )
                        }
                    }
                }
            }

    private fun title(
        c: Connection,
        seriesId: Long,
    ): String =
        c.prepareStatement("SELECT title FROM item WHERE id = ?").use { st ->
            st.setLong(1, seriesId)
            st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else "" }
        }

    private companion object {
        const val MAX_SERIES = 60
    }
}
