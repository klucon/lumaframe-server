/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import javax.sql.DataSource

/** A timeline month: `2023-04` (or [UNDATED]), the photo count and the newest photo for the preview. */
data class TimelineMonth(
    val month: String,
    val count: Int,
    val cover: ItemSummary?,
)

data class TimelinePage(
    val items: List<ItemSummary>,
    val total: Int,
)

/**
 * The photo timeline: library photos by EXIF capture date (the `taken` field), by month from the newest.
 * Photos and videos without a capture date are in the [UNDATED] group.
 */
class PhotoTimelineQueries(
    private val dataSource: DataSource,
) {
    fun months(libraryId: Long): List<TimelineMonth> =
        dataSource.connection.use { c ->
            val rows =
                c
                    .prepareStatement(
                        "SELECT month, count(*), (array_agg(id ORDER BY taken DESC NULLS LAST, id DESC))[1] " +
                            "FROM ($PHOTOS) t GROUP BY month ORDER BY month = '$UNDATED', month DESC",
                    ).use { st ->
                        st.setLong(1, libraryId)
                        st.executeQuery().use { rs ->
                            buildList { while (rs.next()) add(Triple(rs.getString(1), rs.getInt(2), rs.getLong(3))) }
                        }
                    }
            val covers = summaries(c, rows.map { it.third })
            rows.map { (month, count, cover) -> TimelineMonth(month, count, covers[cover]) }
        }

    /** Photos of the month `YYYY-MM` or [UNDATED] from the newest; null = an invalid month. */
    fun photos(
        libraryId: Long,
        month: String,
        offset: Int,
        limit: Int,
    ): TimelinePage? {
        if (month != UNDATED && !MONTH.matches(month)) return null
        return dataSource.connection.use { c ->
            val total =
                c.prepareStatement("SELECT count(*) FROM ($PHOTOS) t WHERE month = ?").use { st ->
                    st.setLong(1, libraryId)
                    st.setString(2, month)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                }
            val ids =
                c
                    .prepareStatement(
                        "SELECT id FROM ($PHOTOS) t WHERE month = ? ORDER BY taken DESC NULLS LAST, id DESC OFFSET ? LIMIT ?",
                    ).use { st ->
                        st.setLong(1, libraryId)
                        st.setString(2, month)
                        st.setInt(3, offset.coerceAtLeast(0))
                        st.setInt(4, limit)
                        st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
                    }
            val summaries = summaries(c, ids)
            TimelinePage(ids.mapNotNull(summaries::get), total)
        }
    }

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
        const val UNDATED = "undated"
        private val MONTH = Regex("^\\d{4}-(0[1-9]|1[0-2])$")

        /** Library photos (and phone videos) with a capture date and month; `taken` is the ISO date and time from EXIF. */
        private const val PHOTOS =
            "SELECT i.id, f.value #>> '{}' AS taken, " +
                "COALESCE(substr(f.value #>> '{}', 1, 7), '$UNDATED') AS month " +
                "FROM item i LEFT JOIN item_field f ON f.item_id = i.id AND f.field = 'taken' " +
                "WHERE i.library_id = ? AND i.kind IN ('photo', 'video')"
    }
}
