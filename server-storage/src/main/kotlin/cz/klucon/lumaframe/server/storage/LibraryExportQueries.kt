/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.ResultSet
import java.time.Instant
import javax.sql.DataSource

/** One title of a library catalogue export: metadata and the watch state of the exporting profile. */
data class ExportedItem(
    val id: Long,
    val kind: String,
    val title: String,
    val originalTitle: String?,
    val year: Int?,
    val plot: String?,
    val addedAt: Instant,
    val genres: List<String>,
    /** External IDs by provider (tmdb, imdb, tvdb, musicbrainz …). */
    val externalIds: Map<String, String>,
    /** Series only: all episodes and those watched. */
    val episodes: Int?,
    val watchedEpisodes: Int?,
    val played: Boolean,
    val playCount: Int,
    val lastPlayedAt: Instant?,
    val positionMs: Long,
)

/** The catalogue of a library without media files: titles, metadata and the watch state of one profile. */
class LibraryExportQueries(
    private val dataSource: DataSource,
) {
    fun export(
        libraryId: Long,
        userId: Long,
        profileId: Long?,
    ): List<ExportedItem> =
        dataSource.connection.use { c ->
            c.prepareStatement(SQL).use { st ->
                val profile = profileId ?: 0L
                listOf(libraryId, userId, profile, userId, profile, libraryId).forEachIndexed { i, v -> st.setLong(i + 1, v) }
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toItem()) } }
            }
        }

    private fun ResultSet.toItem() =
        ExportedItem(
            id = getLong("id"),
            kind = getString("kind"),
            title = getString("title"),
            originalTitle = getString("original_title"),
            year = getInt("year").takeUnless { wasNull() },
            plot = getString("plot"),
            addedAt = getTimestamp("added_at").toInstant(),
            genres = getString("genres")?.split(SEPARATOR).orEmpty(),
            externalIds =
                getString("ids")
                    ?.split(SEPARATOR)
                    ?.mapNotNull { pair -> pair.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }
                    ?.toMap()
                    .orEmpty(),
            episodes = getInt("episodes").takeUnless { wasNull() },
            watchedEpisodes = getInt("watched_episodes").takeUnless { wasNull() },
            played = getBoolean("played"),
            playCount = getInt("play_count"),
            lastPlayedAt = getTimestamp("last_played_at")?.toInstant(),
            positionMs = getLong("position_ms"),
        )

    private companion object {
        const val SEPARATOR = "\u001f"

        /** Titles a user browses: no seasons, episodes, tracks or individual photos (series carry episode counts). */
        const val SQL =
            "WITH eps AS (SELECT s.id AS series_id, e.id AS episode_id FROM item s JOIN item e ON e.kind = 'episode' " +
                "AND (e.parent_id = s.id OR e.parent_id IN (SELECT id FROM item WHERE parent_id = s.id)) " +
                "WHERE s.kind = 'series' AND s.library_id = ?), " +
                "seen AS (SELECT eps.series_id, count(*) AS n FROM eps JOIN user_item_data w ON w.item_id = eps.episode_id " +
                "AND w.user_id = ? AND COALESCE(w.profile_id, 0) = ? AND w.played GROUP BY eps.series_id) " +
                "SELECT i.id, i.kind, i.title, i.original_title, i.year, i.plot, i.added_at, " +
                "(SELECT string_agg(g.label, chr(31) ORDER BY g.label) FROM item_genre g WHERE g.item_id = i.id) AS genres, " +
                "(SELECT string_agg(x.provider || '=' || x.value, chr(31) ORDER BY x.provider) FROM external_id x " +
                "WHERE x.item_id = i.id) AS ids, " +
                "CASE WHEN i.kind = 'series' THEN (SELECT count(*) FROM eps WHERE eps.series_id = i.id) END AS episodes, " +
                "CASE WHEN i.kind = 'series' THEN COALESCE((SELECT n FROM seen WHERE seen.series_id = i.id), 0) END " +
                "AS watched_episodes, " +
                "COALESCE(d.played, false) AS played, COALESCE(d.play_count, 0) AS play_count, d.last_played_at, " +
                "COALESCE(d.position_ms, 0) AS position_ms " +
                "FROM item i LEFT JOIN user_item_data d ON d.item_id = i.id AND d.user_id = ? AND COALESCE(d.profile_id, 0) = ? " +
                "WHERE i.library_id = ? AND i.kind IN ('movie', 'series', 'video', 'audiobook', 'artist', 'album', 'book') " +
                "ORDER BY i.sort_title, i.id"
    }
}
