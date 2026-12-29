/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import javax.sql.DataSource

/** A title for an event: for an episode also the series, season and episode number. */
data class EventItem(
    val id: Long,
    val kind: String,
    val title: String,
    val year: Int?,
    val libraryId: Long,
    val seriesTitle: String?,
    val season: Int?,
    val episode: Int?,
    val addedAt: Instant,
)

/** A finished recording for an event. */
data class EventRecording(
    val id: Long,
    val title: String,
    val station: String,
    val status: String,
    val path: String?,
    val finishedAt: Instant,
)

/** Data for webhook events: titles, newly added library items and finished recordings. */
class WebhookFeedQueries(
    private val dataSource: DataSource,
) {
    fun item(id: Long): EventItem? =
        dataSource.connection.use { c ->
            c.prepareStatement("$ITEM WHERE i.id = ?").use { st ->
                st.setLong(1, id)
                st.executeQuery().use { rs -> if (rs.next()) rs.item() else null }
            }
        }

    /**
     * Titles added in (since, until] (no seasons, tracks or individual photos): the total count and the first [limit]
     * oldest first. A large first scan is one event with a count, not thousands of them.
     */
    fun added(
        since: Instant,
        until: Instant,
        limit: Int,
    ): Pair<Int, List<EventItem>> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT q.*, count(*) OVER () FROM ($ITEM WHERE i.added_at > ? AND i.added_at <= ? " +
                        "AND i.kind IN ('movie', 'series', 'episode', 'video', 'audiobook', 'album', 'book')) q " +
                        "ORDER BY q.added_at, q.id LIMIT ?",
                ).use { st ->
                    st.setTimestamp(1, Timestamp.from(since))
                    st.setTimestamp(2, Timestamp.from(until))
                    st.setInt(3, limit)
                    st.executeQuery().use { rs ->
                        var total = 0
                        val items =
                            buildList {
                                while (rs.next()) {
                                    total = rs.getInt(COUNT_COLUMN)
                                    add(rs.item())
                                }
                            }
                        total to items
                    }
                }
        }

    /** Recordings saved after [since], oldest first. */
    fun recordings(since: Instant): List<EventRecording> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT id, title, station_name, status, path, finished_at FROM live_recording " +
                        "WHERE finished_at > ? AND status IN ('done', 'incomplete') ORDER BY finished_at, id",
                ).use { st ->
                    st.setTimestamp(1, Timestamp.from(since))
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    EventRecording(
                                        rs.getLong(1),
                                        rs.getString(2),
                                        rs.getString(3),
                                        rs.getString(4),
                                        rs.getString(5),
                                        rs.getTimestamp(6).toInstant(),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    private fun ResultSet.item() =
        EventItem(
            getLong(1),
            getString(2),
            getString(3),
            getInt(4).takeUnless { wasNull() },
            getLong(5),
            getString(6),
            getInt(7).takeUnless { wasNull() },
            getInt(8).takeUnless { wasNull() },
            getTimestamp(9).toInstant(),
        )

    private companion object {
        const val COUNT_COLUMN = 10
        const val ITEM =
            "SELECT i.id, i.kind, i.title, i.year, i.library_id, " +
                "CASE WHEN i.kind = 'episode' THEN COALESCE(ss.title, s.title) END AS series_title, " +
                "CASE WHEN i.kind = 'episode' THEN COALESCE(i.season_number, s.season_number) END AS season, " +
                "CASE WHEN i.kind = 'episode' THEN i.episode_number END AS episode, i.added_at " +
                "FROM item i LEFT JOIN item s ON s.id = i.parent_id LEFT JOIN item ss ON ss.id = s.parent_id AND ss.kind = 'series'"
    }
}
