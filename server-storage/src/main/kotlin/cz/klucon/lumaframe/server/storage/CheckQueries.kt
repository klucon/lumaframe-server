/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import javax.sql.DataSource

/** A library check finding: [key] identifies the finding uniquely (for "ignore"). */
data class CheckFinding(
    val code: String,
    val key: String,
    val itemId: Long?,
    val title: String?,
    val path: String?,
    val detail: String?,
    /** Related items (for example the second copy of a duplicate). */
    val related: List<Long> = emptyList(),
)

/** A series and its episodes in the folders for the missing episode check. */
data class SeriesEpisodes(
    val seriesId: Long,
    val title: String,
    val path: String,
    val provider: String,
    val providerId: String,
    /** (season, episode) present in the folders – after manual assignment and with episode ranges. */
    val present: Set<Pair<Int, Int>>,
)

/**
 * Media manager library checks beyond the health check: duplicates, multiple files,
 * missing backgrounds, titles not found and a year different from the provider; input for missing episodes.
 */
class CheckQueries(
    private val dataSource: DataSource,
) {
    fun findings(libraryId: Long): List<CheckFinding> =
        dataSource.connection.use { c ->
            CHECKS.flatMap { (code, sql) ->
                c.prepareStatement(sql).use { st ->
                    st.setLong(1, libraryId)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                val id = rs.getLong(1)
                                val related = (rs.getArray(5)?.array as? Array<*>)?.mapNotNull { (it as? Number)?.toLong() }.orEmpty()
                                add(CheckFinding(code, id.toString(), id, rs.getString(2), rs.getString(3), rs.getString(4), related - id))
                            }
                        }
                    }
                }
            }
        }

    /** Matched series of the library with the episodes present. */
    fun series(libraryId: Long): List<SeriesEpisodes> =
        dataSource.connection.use { c ->
            c.prepareStatement(SERIES).use { st ->
                st.setLong(1, libraryId)
                st.executeQuery().use { rs ->
                    val rows =
                        buildList {
                            while (rs.next()) {
                                add(
                                    rs.getLong(1) to listOf(rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)),
                                )
                            }
                        }
                    rows.map { (id, r) -> SeriesEpisodes(id, r[0], r[1], r[2], r[3], present(c, id)) }
                }
            }
        }

    private fun present(
        c: java.sql.Connection,
        seriesId: Long,
    ): Set<Pair<Int, Int>> =
        c.prepareStatement(PRESENT).use { st ->
            st.setLong(1, seriesId)
            st.executeQuery().use { rs ->
                buildSet {
                    while (rs.next()) {
                        val season = rs.getInt(1)
                        val first = rs.getInt(2)
                        val last = rs.getInt(3).takeUnless { rs.wasNull() } ?: first
                        for (episode in first..maxOf(first, last)) add(season to episode)
                    }
                }
            }
        }

    private companion object {
        const val TOP = "i.library_id = ? AND i.parent_id IS NULL AND i.kind IN ('movie', 'series')"

        /** Video files of the library (movies, episodes, videos) for the Media Doctor checks. */
        const val VIDEO = "i.library_id = ? AND i.kind IN ('movie', 'episode', 'video')"

        /** What common players (TVs, phones, browsers) play directly; anything else leads to a conversion. */
        const val DIRECT_VIDEO = "'h264', 'hevc', 'av1', 'vp9'"
        const val DIRECT_AUDIO = "'aac', 'ac3', 'eac3', 'mp3', 'opus', 'flac', 'vorbis'"
        const val DIRECT_CONTAINERS = "'matroska', 'mov', 'mp4', 'webm', 'mpegts'"

        /** code → SQL (id, title, path, detail, related ids) */
        val CHECKS =
            linkedMapOf(
                "duplicate" to
                    "SELECT i.id, i.title, i.path, m.provider || ' ' || m.provider_id, d.ids FROM item i " +
                    "JOIN item_provider_metadata m ON m.item_id = i.id AND m.provider_id IS NOT NULL " +
                    "JOIN (SELECT m2.provider, m2.provider_id, i2.kind, array_agg(i2.id) AS ids FROM item i2 " +
                    "JOIN item_provider_metadata m2 ON m2.item_id = i2.id WHERE i2.library_id = ? AND i2.parent_id IS NULL " +
                    "AND m2.provider_id IS NOT NULL GROUP BY 1, 2, 3 HAVING count(*) > 1) d " +
                    "ON d.provider = m.provider AND d.provider_id = m.provider_id AND d.kind = i.kind " +
                    // only items of the checked library – not the same title from another library
                    "AND i.id = ANY (d.ids) ORDER BY i.sort_title, i.id",
                "multiple-files" to
                    "SELECT i.id, i.title, i.path, count(f.id)::text, NULL::bigint[] FROM item i JOIN media_file f ON f.item_id = i.id " +
                    "WHERE $TOP GROUP BY i.id HAVING count(f.id) > 1 ORDER BY i.sort_title, i.id",
                "missing-fanart" to
                    "SELECT i.id, i.title, i.path, NULL::text, NULL::bigint[] FROM item i WHERE $TOP " +
                    "AND NOT EXISTS (SELECT 1 FROM item_image im WHERE im.item_id = i.id AND im.kind IN ('fanart', 'landscape')) " +
                    "AND NOT EXISTS (SELECT 1 FROM item_remote_image r " +
                    "WHERE r.item_id = i.id AND r.kind = 'fanart' AND r.path IS NOT NULL) " +
                    "ORDER BY i.sort_title, i.id",
                "unmatched" to
                    "SELECT i.id, i.title, i.path, NULL::text, NULL::bigint[] FROM item i WHERE $TOP " +
                    "AND NOT EXISTS (SELECT 1 FROM item_provider_metadata m WHERE m.item_id = i.id AND m.provider_id IS NOT NULL) " +
                    "AND EXISTS (SELECT 1 FROM item_provider_metadata m WHERE m.item_id = i.id) ORDER BY i.sort_title, i.id",
                // Media Doctor: technical findings from the ffprobe analysis of video files.
                "no-audio" to
                    "SELECT DISTINCT ON (i.id) i.id, i.title, f.path, NULL::text, NULL::bigint[] FROM item i " +
                    "JOIN media_file f ON f.item_id = i.id WHERE $VIDEO AND f.media_info -> 'video' IS NOT NULL " +
                    "AND jsonb_typeof(f.media_info -> 'video') = 'object' " +
                    "AND jsonb_array_length(COALESCE(f.media_info -> 'audio', '[]'::jsonb)) = 0 ORDER BY i.id",
                "video-transcode" to
                    "SELECT DISTINCT ON (i.id) i.id, i.title, f.path, (f.media_info -> 'video' ->> 'codec') || " +
                    "CASE WHEN (f.media_info -> 'video' ->> 'bitDepth')::int > 8 " +
                    "THEN ' ' || (f.media_info -> 'video' ->> 'bitDepth') || '-bit' " +
                    "ELSE '' END, NULL::bigint[] FROM item i JOIN media_file f ON f.item_id = i.id WHERE $VIDEO " +
                    "AND jsonb_typeof(f.media_info -> 'video') = 'object' " +
                    "AND (f.media_info -> 'video' ->> 'codec' NOT IN ($DIRECT_VIDEO) " +
                    "OR (f.media_info -> 'video' ->> 'codec' = 'h264' " +
                    "AND (f.media_info -> 'video' ->> 'bitDepth')::int > 8)) ORDER BY i.id",
                "audio-transcode" to
                    "SELECT DISTINCT ON (i.id) i.id, i.title, f.path, " +
                    "(SELECT string_agg(DISTINCT a ->> 'codec', ', ') FROM jsonb_array_elements(f.media_info -> 'audio') a), " +
                    "NULL::bigint[] FROM item i JOIN media_file f ON f.item_id = i.id WHERE $VIDEO " +
                    "AND jsonb_array_length(COALESCE(f.media_info -> 'audio', '[]'::jsonb)) > 0 AND NOT EXISTS " +
                    "(SELECT 1 FROM jsonb_array_elements(f.media_info -> 'audio') a WHERE a ->> 'codec' IN ($DIRECT_AUDIO)) ORDER BY i.id",
                "container-unusual" to
                    "SELECT DISTINCT ON (i.id) i.id, i.title, f.path, f.media_info ->> 'container', NULL::bigint[] FROM item i " +
                    "JOIN media_file f ON f.item_id = i.id WHERE $VIDEO AND jsonb_typeof(f.media_info -> 'video') = 'object' " +
                    "AND f.media_info ->> 'container' NOT IN ($DIRECT_CONTAINERS) ORDER BY i.id",
                "provider-year" to
                    "SELECT i.id, i.title, i.path, i.year || ' ≠ ' || (m.fields ->> 'year'), NULL::bigint[] FROM item i " +
                    "JOIN item_provider_metadata m ON m.item_id = i.id AND m.provider_id IS NOT NULL AND NOT m.manual WHERE $TOP " +
                    "AND i.year IS NOT NULL AND (m.fields ->> 'year') IS NOT NULL AND abs(i.year - (m.fields ->> 'year')::int) > 1 " +
                    "ORDER BY i.sort_title, i.id",
            )
        const val SERIES =
            "SELECT i.id, i.title, i.path, m.provider, m.provider_id FROM item i JOIN item_provider_metadata m ON m.item_id = i.id " +
                "WHERE i.library_id = ? AND i.parent_id IS NULL AND i.kind = 'series' AND m.provider_id IS NOT NULL ORDER BY i.sort_title"
        const val PRESENT =
            "SELECT COALESCE(em.season, s.season_number), COALESCE(em.episode, e.episode_number), " +
                "CASE WHEN em.item_id IS NOT NULL THEN em.episode_end ELSE e.episode_end END " +
                "FROM item s JOIN item e ON e.parent_id = s.id LEFT JOIN episode_mapping em ON em.item_id = e.id " +
                "WHERE s.parent_id = ? AND e.kind = 'episode' AND COALESCE(em.season, s.season_number) IS NOT NULL " +
                "AND COALESCE(em.episode, e.episode_number) IS NOT NULL"
    }
}
