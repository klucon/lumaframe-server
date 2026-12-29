/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import javax.sql.DataSource

/** Photos taken on this day [yearsAgo] years ago ([date]); [items] = the first ones for the preview. */
data class OnThisDay(
    val yearsAgo: Int,
    val date: LocalDate,
    val total: Int,
    val items: List<ItemSummary>,
)

/** An automatic album: consecutive days with many photos (a trip, a celebration). */
data class PhotoEvent(
    val from: LocalDate,
    val to: LocalDate,
    val count: Int,
    val cover: ItemSummary?,
)

/**
 * Memories in photos from the capture date (EXIF `taken`): "on this day" in earlier years and automatic
 * albums of events – days with photos and at most [MAX_GAP_DAYS] day without photos between them, together at least
 * [MIN_EVENT_PHOTOS] photos.
 * Everything is computed on the server from the library itself; nothing leaves it.
 */
class PhotoMemoriesQueries(
    private val dataSource: DataSource,
) {
    fun onThisDay(
        libraryId: Long,
        today: LocalDate,
        preview: Int = PREVIEW,
    ): List<OnThisDay> =
        dataSource.connection.use { c ->
            val years =
                c
                    .prepareStatement(
                        "SELECT day, count(*), (array_agg(id ORDER BY taken, id))[1:?] FROM ($DAYS) t " +
                            "WHERE substr(day, 6, 5) = ? AND day < ? GROUP BY day ORDER BY day DESC",
                    ).use { st ->
                        st.setInt(1, preview)
                        st.setLong(2, libraryId)
                        st.setString(3, "%02d-%02d".format(today.monthValue, today.dayOfMonth))
                        st.setString(4, today.toString())
                        st.executeQuery().use { rs ->
                            buildList {
                                while (rs.next()) add(Triple(LocalDate.parse(rs.getString(1)), rs.getInt(2), rs.ids(3)))
                            }
                        }
                    }
            val summaries = summaries(c, years.flatMap { it.third })
            years.map { (date, total, ids) -> OnThisDay(today.year - date.year, date, total, ids.mapNotNull(summaries::get)) }
        }

    fun events(
        libraryId: Long,
        limit: Int = MAX_EVENTS,
    ): List<PhotoEvent> =
        dataSource.connection.use { c ->
            val days =
                c
                    .prepareStatement(
                        "SELECT day, count(*), (array_agg(id ORDER BY taken DESC, id DESC))[1] FROM ($DAYS) t GROUP BY day",
                    ).use { st ->
                        st.setLong(1, libraryId)
                        st.executeQuery().use { rs ->
                            buildList { while (rs.next()) add(Triple(LocalDate.parse(rs.getString(1)), rs.getInt(2), rs.getLong(3))) }
                        }
                    }
            val events = cluster(days).sortedByDescending { it.first }.take(limit)
            val covers = summaries(c, events.map { it.third.third })
            events.map { (from, last, info) -> PhotoEvent(from, last, info.second, covers[info.third]) }
        }

    /** Random photos of the library (display boards). */
    fun randomPhotos(
        libraryId: Long,
        limit: Int,
    ): List<ItemSummary> =
        dataSource.connection.use { c ->
            c.prepareStatement("$ITEM_SUMMARY_SQL WHERE i.library_id = ? AND i.kind = 'photo' ORDER BY random() LIMIT ?").use { st ->
                st.setLong(1, libraryId)
                st.setInt(2, limit)
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSummary()) } }
            }
        }

    /** Photos of an event (or any range of days) in the order they were taken. */
    fun photos(
        libraryId: Long,
        from: LocalDate,
        to: LocalDate,
        offset: Int,
        limit: Int,
    ): TimelinePage =
        dataSource.connection.use { c ->
            val range = "FROM ($DAYS) t WHERE day BETWEEN ? AND ?"
            val total =
                c.prepareStatement("SELECT count(*) $range").use { st ->
                    st.bind(libraryId, from, to)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                }
            val ids =
                c.prepareStatement("SELECT id $range ORDER BY taken, id OFFSET ? LIMIT ?").use { st ->
                    st.bind(libraryId, from, to)
                    st.setInt(4, offset.coerceAtLeast(0))
                    st.setInt(5, limit)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
                }
            val summaries = summaries(c, ids)
            TimelinePage(ids.mapNotNull(summaries::get), total)
        }

    private fun java.sql.PreparedStatement.bind(
        libraryId: Long,
        from: LocalDate,
        to: LocalDate,
    ) {
        setLong(1, libraryId)
        setString(2, from.toString())
        setString(3, to.toString())
    }

    private fun java.sql.ResultSet.ids(column: Int): List<Long> =
        (getArray(column)?.array as? Array<*>)?.mapNotNull { (it as? Number)?.toLong() }.orEmpty()

    private fun summaries(
        c: Connection,
        ids: List<Long>,
    ): Map<Long, ItemSummary> {
        if (ids.isEmpty()) return emptyMap()
        return c.prepareStatement("$ITEM_SUMMARY_SQL WHERE i.id = ANY (?)").use { st ->
            st.setArray(1, c.createArrayOf("bigint", ids.distinct().toTypedArray()))
            st.executeQuery().use { rs -> buildMap { while (rs.next()) rs.toSummary().let { put(it.id, it) } } }
        }
    }

    companion object {
        const val MIN_EVENT_PHOTOS = 15
        const val MAX_GAP_DAYS = 1L
        const val PREVIEW = 24
        const val MAX_EVENTS = 60

        /** Photos and phone videos with a capture day (`YYYY-MM-DD`). */
        private const val DAYS =
            "SELECT i.id, f.value #>> '{}' AS taken, substr(f.value #>> '{}', 1, 10) AS day " +
                "FROM item i JOIN item_field f ON f.item_id = i.id AND f.field = 'taken' " +
                "WHERE i.library_id = ? AND i.kind IN ('photo', 'video') AND (f.value #>> '{}') ~ '^\\d{4}-\\d{2}-\\d{2}'"

        /**
         * Days (day, count, newest photo) into events: neighbouring days at most [MAX_GAP_DAYS] apart belong together;
         * an event needs [MIN_EVENT_PHOTOS] photos. Result: first day, last day, (photos, count, newest photo of the last day).
         */
        internal fun cluster(days: List<Triple<LocalDate, Int, Long>>): List<Triple<LocalDate, LocalDate, Triple<Int, Int, Long>>> {
            val result = mutableListOf<Triple<LocalDate, LocalDate, Triple<Int, Int, Long>>>()
            var group = mutableListOf<Triple<LocalDate, Int, Long>>()

            fun close() {
                val count = group.sumOf { it.second }
                if (count >=
                    MIN_EVENT_PHOTOS
                ) {
                    result +=
                        Triple(group.first().first, group.last().first, Triple(group.size, count, group.last().third))
                }
            }
            for (day in days.sortedBy { it.first }) {
                if (group.isNotEmpty() && ChronoUnit.DAYS.between(group.last().first, day.first) > MAX_GAP_DAYS + 1) {
                    close()
                    group = mutableListOf()
                }
                group += day
            }
            if (group.isNotEmpty()) close()
            return result
        }
    }
}
