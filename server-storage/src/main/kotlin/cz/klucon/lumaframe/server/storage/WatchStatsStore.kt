/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.sql.DataSource

/** Time spent on a title (movie or series) and the number of distinct episodes. */
data class TitleWatch(
    val itemId: Long,
    val ms: Long,
    val episodes: Int,
)

data class NamedWatch(
    val id: Long?,
    val name: String,
    val ms: Long,
)

data class MonthWatch(
    val month: Int,
    val libraryMs: Long,
    val liveMs: Long,
)

/** Watch statistics of one profile for a year. */
data class WatchStats(
    val year: Int,
    val years: List<Int>,
    val since: LocalDate?,
    val libraryMs: Long,
    val liveMs: Long,
    val titles: Int,
    val days: Int,
    val months: List<MonthWatch>,
    val series: List<TitleWatch>,
    val movies: List<TitleWatch>,
    val stations: List<NamedWatch>,
    val genres: List<NamedWatch>,
    val bestDay: Pair<LocalDate, Long>?,
    /** Monday … Sunday. */
    val weekdays: List<Long>,
)

/**
 * Live TV watching (recording) and statistics from the playback history of libraries and live TV.
 * Profile null = the account's main profile; only actual watching time counts (watched_ms).
 */
class WatchStatsStore(
    private val dataSource: DataSource,
) {
    fun liveStart(
        userId: Long,
        profileId: Long?,
        stationId: Long,
        name: String,
        watchedMs: Long,
    ): Long =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    """
                    INSERT INTO live_watch_history (user_id, profile_id, station_id, station_name, watched_ms)
                    SELECT ?, ?, s.id, ?, ? FROM live_station s WHERE s.id = ? RETURNING id
                    """.trimIndent(),
                ).use { st ->
                    st.setLong(1, userId)
                    st.setNullableLong(2, profileId)
                    st.setString(3, name.take(MAX_NAME))
                    st.setLong(4, watchedMs.coerceAtLeast(0))
                    st.setLong(5, stationId)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else -1 }
                }
        }

    fun liveAdd(
        id: Long,
        watchedMs: Long,
    ) {
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE live_watch_history SET watched_ms = watched_ms + ?, last_seen_at = now() WHERE id = ?").use {
                it.setLong(1, watchedMs.coerceAtLeast(0))
                it.setLong(2, id)
                it.executeUpdate()
            }
        }
    }

    fun stats(
        userId: Long,
        profileId: Long?,
        year: Int,
        zone: ZoneId,
    ): WatchStats =
        dataSource.connection.use { c ->
            val q =
                Query(
                    c,
                    userId,
                    profileId,
                    zone,
                    LocalDate.of(year, 1, 1).atStartOfDay(zone).toInstant(),
                    LocalDate.of(year + 1, 1, 1).atStartOfDay(zone).toInstant(),
                )
            val months = q.months()
            val days = q.days()
            WatchStats(
                year = year,
                years = q.years(),
                since = q.since(),
                libraryMs = months.sumOf { it.libraryMs },
                liveMs = months.sumOf { it.liveMs },
                titles = q.titles(),
                days = days.size,
                months = months,
                series = q.series(),
                movies = q.movies(),
                stations = q.stations(),
                genres = q.genres(),
                bestDay = days.maxByOrNull { it.second },
                weekdays = (1..WEEK).map { d -> days.filter { it.first.dayOfWeek.value == d }.sumOf { it.second } },
            )
        }

    /** Queries of one computation: account, profile, time zone and year range. */
    private class Query(
        val c: Connection,
        val userId: Long,
        val profileId: Long?,
        val zone: ZoneId,
        val from: Instant,
        val to: Instant,
    ) {
        private val owner = "user_id = ? AND profile_id IS NOT DISTINCT FROM ?"
        private val range = "started_at >= ? AND started_at < ? AND watched_ms > 0"

        /** Both histories: kind (L = library, T = live TV), start, time, item, channel. */
        private val both =
            """
            (SELECT 'L' AS kind, started_at, watched_ms, item_id, NULL::bigint AS station_id FROM playback_history WHERE $owner AND $range
             UNION ALL
             SELECT 'T', started_at, watched_ms, NULL, station_id FROM live_watch_history WHERE $owner AND $range) w
            """.trimIndent()

        private fun PreparedStatement.bindBoth(
            first: Int = 1,
            extra: (Int) -> Unit = {},
        ) {
            var n = first
            repeat(2) {
                setLong(n++, userId)
                setNullableLong(n++, profileId)
                setTimestamp(n++, Timestamp.from(from))
                setTimestamp(n++, Timestamp.from(to))
            }
            extra(n)
        }

        private fun <T> rows(
            sql: String,
            bind: PreparedStatement.() -> Unit,
            map: (java.sql.ResultSet) -> T,
        ): List<T> =
            c.prepareStatement(sql).use { st ->
                st.bind()
                st.executeQuery().use { rs -> generateSequence { if (rs.next()) map(rs) else null }.toList() }
            }

        fun months(): List<MonthWatch> {
            val sums =
                rows(
                    "SELECT EXTRACT(MONTH FROM started_at AT TIME ZONE ?)::int, kind, SUM(watched_ms) FROM $both GROUP BY 1, 2",
                    {
                        setString(1, zone.id)
                        bindBoth(2)
                    },
                ) { Triple(it.getInt(1), it.getString(2), it.getLong(3)) }
            return (1..MONTHS).map { m ->
                MonthWatch(
                    m,
                    sums.filter { it.first == m && it.second == "L" }.sumOf { it.third },
                    sums
                        .filter {
                            it.first == m &&
                                it.second == "T"
                        }.sumOf { it.third },
                )
            }
        }

        fun days(): List<Pair<LocalDate, Long>> =
            rows(
                "SELECT (started_at AT TIME ZONE ?)::date, SUM(watched_ms) FROM $both GROUP BY 1",
                {
                    setString(1, zone.id)
                    bindBoth(2)
                },
            ) { it.getDate(1).toLocalDate() to it.getLong(2) }

        fun years(): List<Int> =
            rows(
                """
                SELECT DISTINCT EXTRACT(YEAR FROM started_at AT TIME ZONE ?)::int FROM (
                  SELECT started_at FROM playback_history WHERE $owner AND watched_ms > 0
                  UNION ALL SELECT started_at FROM live_watch_history WHERE $owner AND watched_ms > 0) a ORDER BY 1 DESC
                """.trimIndent(),
                {
                    setString(1, zone.id)
                    setLong(2, userId)
                    setNullableLong(3, profileId)
                    setLong(4, userId)
                    setNullableLong(5, profileId)
                },
            ) { it.getInt(1) }

        fun since(): LocalDate? =
            rows(
                """
                SELECT MIN((started_at AT TIME ZONE ?)::date) FROM (
                  SELECT started_at FROM playback_history WHERE $owner AND watched_ms > 0
                  UNION ALL SELECT started_at FROM live_watch_history WHERE $owner AND watched_ms > 0) a
                """.trimIndent(),
                {
                    setString(1, zone.id)
                    setLong(2, userId)
                    setNullableLong(3, profileId)
                    setLong(4, userId)
                    setNullableLong(5, profileId)
                },
            ) { it.getDate(1)?.toLocalDate() }.firstOrNull()

        fun titles(): Int =
            rows("SELECT COUNT(DISTINCT item_id) FROM $both WHERE kind = 'L' AND item_id IS NOT NULL", { bindBoth() }) { it.getInt(1) }
                .firstOrNull() ?: 0

        /** The title root: a movie or video itself, episode → series (through the season). */
        private val roots =
            """
            SELECT CASE WHEN i.kind = 'episode' THEN COALESCE(CASE WHEN p.kind = 'season' THEN p.parent_id END, p.id, i.id) ELSE i.id END AS root,
                   i.kind, i.id AS item, w.watched_ms
            FROM $both JOIN item i ON i.id = w.item_id LEFT JOIN item p ON p.id = i.parent_id
            WHERE w.kind = 'L'
            """.trimIndent()

        fun series(): List<TitleWatch> =
            rows(
                """
                SELECT root, SUM(watched_ms), COUNT(DISTINCT item) FROM ($roots) r
                WHERE kind = 'episode' GROUP BY root ORDER BY 2 DESC LIMIT ?
                """.trimIndent(),
                { bindBoth { setInt(it, TOP_CANDIDATES) } },
            ) { TitleWatch(it.getLong(1), it.getLong(2), it.getInt(3)) }

        fun movies(): List<TitleWatch> =
            rows(
                "SELECT root, SUM(watched_ms) FROM ($roots) r WHERE kind = 'movie' GROUP BY root ORDER BY 2 DESC LIMIT ?",
                { bindBoth { setInt(it, TOP_CANDIDATES) } },
            ) { TitleWatch(it.getLong(1), it.getLong(2), 1) }

        fun genres(): List<NamedWatch> =
            rows(
                """
                SELECT MIN(g.label), SUM(r.watched_ms) FROM ($roots) r JOIN item_genre g ON g.item_id = r.root
                GROUP BY g.genre ORDER BY 2 DESC LIMIT ?
                """.trimIndent(),
                { bindBoth { setInt(it, TOP_GENRES) } },
            ) { NamedWatch(null, it.getString(1), it.getLong(2)) }

        // Deleted channels (station_id NULL) stay separate by their stored name, not in one row.
        fun stations(): List<NamedWatch> =
            rows(
                """
                SELECT h.station_id, COALESCE(MAX(COALESCE(s.custom_name, s.name)), MAX(h.station_name)), SUM(h.watched_ms)
                FROM live_watch_history h LEFT JOIN live_station s ON s.id = h.station_id
                WHERE h.user_id = ? AND h.profile_id IS NOT DISTINCT FROM ? AND h.started_at >= ? AND h.started_at < ? AND h.watched_ms > 0
                GROUP BY h.station_id, CASE WHEN h.station_id IS NULL THEN h.station_name END ORDER BY 3 DESC LIMIT ?
                """.trimIndent(),
                {
                    setLong(1, userId)
                    setNullableLong(2, profileId)
                    setTimestamp(3, Timestamp.from(from))
                    setTimestamp(4, Timestamp.from(to))
                    setInt(5, TOP)
                },
            ) { NamedWatch(it.getLong(1).takeUnless { _ -> it.wasNull() }, it.getString(2), it.getLong(3)) }
    }

    private companion object {
        const val MAX_NAME = 200
        const val MONTHS = 12
        const val WEEK = 7
        const val TOP = 5

        // More candidates for movies and series: the route drops titles from libraries the profile cannot see, and only then takes 5.
        const val TOP_CANDIDATES = 25
        const val TOP_GENRES = 6
    }
}

private fun PreparedStatement.setNullableLong(
    index: Int,
    value: Long?,
) {
    if (value == null) setNull(index, Types.BIGINT) else setLong(index, value)
}
