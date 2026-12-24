/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.ResultSet
import java.sql.Types
import javax.sql.DataSource

/** A file segment: `intro` = the opening theme, `credits` = the end credits. */
data class MediaSegment(
    val kind: String,
    val startMs: Long,
    val endMs: Long,
    val manual: Boolean = false,
)

/** A season episode for segment detection; [pending] = not compared yet (new, changed, or more episodes were added). */
data class SegmentFile(
    val id: Long,
    val itemId: Long,
    val path: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val pending: Boolean,
)

class SegmentStore(
    private val dataSource: DataSource,
) {
    fun segments(fileId: Long): List<MediaSegment> =
        query(
            "SELECT kind, start_ms, end_ms, manual FROM media_segment WHERE file_id = ? AND start_ms IS NOT NULL ORDER BY start_ms",
            fileId,
        ) {
            MediaSegment(it.getString(1), it.getLong(2), it.getLong(3), it.getBoolean(4))
        }

    /** A manual mark by the administrator; [range] null = remove the segment (detection does not restore it). */
    fun setManual(
        fileId: Long,
        kind: String,
        range: LongRange?,
    ) = dataSource.connection.use { c ->
        c
            .prepareStatement(
                "INSERT INTO media_segment (file_id, kind, start_ms, end_ms, manual) VALUES (?, ?, ?, ?, true) " +
                    "ON CONFLICT (file_id, kind) DO UPDATE SET start_ms = excluded.start_ms, end_ms = excluded.end_ms, manual = true",
            ).use { st ->
                st.setLong(1, fileId)
                st.setString(2, kind)
                st.setObject(3, range?.first, Types.BIGINT)
                st.setObject(4, range?.last, Types.BIGINT)
                st.executeUpdate()
            }
    }

    /** Seasons with uncompared episodes; most recently played first. */
    fun pendingSeasons(): List<Long> =
        query(
            "SELECT f.parent_id FROM ($FILES) f WHERE f.pending GROUP BY f.parent_id ORDER BY " +
                "(SELECT max(h.started_at) FROM playback_history h JOIN item e ON e.id = h.item_id WHERE e.parent_id = f.parent_id) " +
                "DESC NULLS LAST, f.parent_id",
        ) { it.getLong(1) }

    /** Season episodes in order. */
    fun season(seasonId: Long): List<SegmentFile> =
        query("SELECT * FROM ($FILES) f WHERE f.parent_id = ? ORDER BY f.episode_number NULLS LAST, f.item_id, f.id", seasonId) {
            SegmentFile(
                it.getLong("id"),
                it.getLong("item_id"),
                it.getString("path"),
                it.getLong("size_bytes"),
                it.getLong("duration_ms"),
                it.getBoolean("pending"),
            )
        }

    /** Stores the comparison result; manual marks stay. */
    fun saveScan(
        file: SegmentFile,
        compared: Int,
        found: List<MediaSegment>,
    ) = dataSource.connection.use { c ->
        c.autoCommit = false
        try {
            c.prepareStatement("DELETE FROM media_segment WHERE file_id = ? AND NOT manual").use { st ->
                st.setLong(1, file.id)
                st.executeUpdate()
            }
            c
                .prepareStatement(
                    "INSERT INTO media_segment (file_id, kind, start_ms, end_ms) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING",
                ).use { st ->
                    for (s in found) {
                        st.setLong(1, file.id)
                        st.setString(2, s.kind)
                        st.setLong(3, s.startMs)
                        st.setLong(4, s.endMs)
                        st.executeUpdate()
                    }
                }
            c
                .prepareStatement(
                    "INSERT INTO media_segment_scan (file_id, size_bytes, compared) VALUES (?, ?, ?) ON CONFLICT (file_id) " +
                        "DO UPDATE SET size_bytes = excluded.size_bytes, compared = excluded.compared, scanned_at = now()",
                ).use { st ->
                    st.setLong(1, file.id)
                    st.setLong(2, file.sizeBytes)
                    st.setInt(3, compared)
                    st.executeUpdate()
                }
            c.commit()
        } finally {
            c.rollback()
            c.autoCommit = true
        }
    }

    private fun <T> query(
        sql: String,
        param: Long? = null,
        row: (ResultSet) -> T,
    ): List<T> =
        dataSource.connection.use { c ->
            c.prepareStatement(sql).use { st ->
                param?.let { st.setLong(1, it) }
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(row(rs)) } }
            }
        }

    companion object {
        /** How many neighbouring episodes each episode is compared with. */
        const val NEIGHBOURS = 4

        private const val FILES =
            "SELECT e.*, (e.others > 0 AND (sc.file_id IS NULL OR sc.size_bytes <> e.size_bytes OR " +
                "sc.compared < least($NEIGHBOURS, e.others))) AS pending FROM (" +
                "SELECT mf.id, mf.item_id, mf.path, mf.size_bytes, i.parent_id, i.episode_number, " +
                "CAST(mf.media_info->>'durationMs' AS numeric)::bigint AS duration_ms, " +
                "count(*) OVER (PARTITION BY i.parent_id) - 1 AS others " +
                "FROM media_file mf JOIN item i ON i.id = mf.item_id WHERE i.kind = 'episode' AND mf.part = 1 " +
                "AND jsonb_array_length(coalesce(mf.media_info->'audio', '[]'::jsonb)) > 0 AND mf.media_info->>'durationMs' IS NOT NULL" +
                ") e LEFT JOIN media_segment_scan sc ON sc.file_id = e.id"
    }
}
