/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import javax.sql.DataSource

/** Playback quality reported by the player (totals since the start of watching). */
data class PlaybackStats(
    val startupMs: Int? = null,
    val stalls: Int = 0,
    val stallMs: Long = 0,
    val droppedFrames: Int = 0,
    val bandwidthKbps: Int? = null,
    val error: String? = null,
)

data class PlaybackRecord(
    val id: Long,
    val user: String,
    val profile: String?,
    val itemId: Long?,
    val title: String,
    val device: String?,
    val ip: String?,
    val method: String,
    val hardware: Boolean,
    val sourceCodec: String?,
    val sourceWidth: Int?,
    val sourceHdr: String?,
    val startedAt: Instant,
    val lastSeenAt: Instant,
    val startPositionMs: Long,
    val positionMs: Long,
    val durationMs: Long?,
    val watchedMs: Long,
    val stats: PlaybackStats,
)

/** Playback history: starting a session, ongoing updates, listing for the admin. */
class PlaybackHistoryStore(
    val dataSource: DataSource,
) {
    /** A new session; the source (codec, width, HDR) from the item's first file. */
    fun start(
        userId: Long,
        profileId: Long?,
        itemId: Long,
        device: String?,
        ip: String?,
        positionMs: Long,
        method: String,
        hardware: Boolean,
    ): Long =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    """
                    INSERT INTO playback_history (user_id, profile_id, item_id, title, device, ip, method, hardware,
                      source_codec, source_width, source_hdr, start_position_ms, position_ms)
                    SELECT ?, ?, i.id, i.title, ?, ?, ?, ?, v->>'codec', (v->>'width')::int, v->>'hdr', ?, ?
                    FROM item i LEFT JOIN LATERAL (
                      SELECT f.media_info::jsonb->'video' AS v FROM media_file f WHERE f.item_id = i.id ORDER BY f.part, f.id LIMIT 1
                    ) m ON true
                    WHERE i.id = ?
                    RETURNING id
                    """.trimIndent(),
                ).use { st ->
                    var n = 0
                    st.setLong(++n, userId)
                    if (profileId == null) st.setNull(++n, Types.BIGINT) else st.setLong(++n, profileId)
                    st.setString(++n, device)
                    st.setString(++n, ip)
                    st.setString(++n, method)
                    st.setBoolean(++n, hardware)
                    st.setLong(++n, positionMs)
                    st.setLong(++n, positionMs)
                    st.setLong(++n, itemId)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else -1 }
                }
        }

    /** Progress: position, watched increment, playback method and quality (statistics are totals, the highest is kept). */
    fun update(
        id: Long,
        positionMs: Long,
        durationMs: Long?,
        watchedDeltaMs: Long,
        method: String,
        hardware: Boolean,
        stats: PlaybackStats?,
    ) {
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    """
                    UPDATE playback_history SET last_seen_at = now(), position_ms = ?, duration_ms = COALESCE(?, duration_ms),
                      watched_ms = watched_ms + ?, method = ?, hardware = ?,
                      startup_ms = COALESCE(startup_ms, ?), stalls = GREATEST(stalls, ?), stall_ms = GREATEST(stall_ms, ?),
                      dropped_frames = GREATEST(dropped_frames, ?), bandwidth_kbps = COALESCE(?, bandwidth_kbps),
                      error = COALESCE(?, error)
                    WHERE id = ?
                    """.trimIndent(),
                ).use { st ->
                    var n = 0
                    st.setLong(++n, positionMs)
                    if (durationMs == null) st.setNull(++n, Types.BIGINT) else st.setLong(++n, durationMs)
                    st.setLong(++n, watchedDeltaMs.coerceAtLeast(0))
                    st.setString(++n, method)
                    st.setBoolean(++n, hardware)
                    if (stats?.startupMs == null) st.setNull(++n, Types.INTEGER) else st.setInt(++n, stats.startupMs)
                    st.setInt(++n, stats?.stalls ?: 0)
                    st.setLong(++n, stats?.stallMs ?: 0)
                    st.setInt(++n, stats?.droppedFrames ?: 0)
                    if (stats?.bandwidthKbps == null) st.setNull(++n, Types.INTEGER) else st.setInt(++n, stats.bandwidthKbps)
                    st.setString(++n, stats?.error?.take(MAX_ERROR))
                    st.setLong(++n, id)
                    st.executeUpdate()
                }
        }
    }

    fun recent(limit: Int): List<PlaybackRecord> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    """
                    SELECT h.*, u.display_name, u.username, p.name AS profile_name FROM playback_history h
                    JOIN user_account u ON u.id = h.user_id LEFT JOIN user_profile p ON p.id = h.profile_id
                    ORDER BY h.started_at DESC LIMIT ?
                    """.trimIndent(),
                ).use { st ->
                    st.setInt(1, limit)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toRecord()) } }
                }
        }

    private fun ResultSet.toRecord() =
        PlaybackRecord(
            id = getLong("id"),
            user = getString("display_name").ifBlank { getString("username") },
            profile = getString("profile_name"),
            itemId = getLong("item_id").takeUnless { wasNull() },
            title = getString("title"),
            device = getString("device"),
            ip = getString("ip"),
            method = getString("method"),
            hardware = getBoolean("hardware"),
            sourceCodec = getString("source_codec"),
            sourceWidth = getInt("source_width").takeUnless { wasNull() },
            sourceHdr = getString("source_hdr"),
            startedAt = getTimestamp("started_at").toInstant(),
            lastSeenAt = getTimestamp("last_seen_at").toInstant(),
            startPositionMs = getLong("start_position_ms"),
            positionMs = getLong("position_ms"),
            durationMs = getLong("duration_ms").takeUnless { wasNull() },
            watchedMs = getLong("watched_ms"),
            stats =
                PlaybackStats(
                    getInt("startup_ms").takeUnless { wasNull() },
                    getInt("stalls"),
                    getLong("stall_ms"),
                    getInt("dropped_frames"),
                    getInt("bandwidth_kbps").takeUnless { wasNull() },
                    getString("error"),
                ),
        )

    private companion object {
        const val MAX_ERROR = 500
    }
}
