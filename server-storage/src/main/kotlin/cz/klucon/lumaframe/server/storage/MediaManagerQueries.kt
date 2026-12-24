/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import javax.sql.DataSource

/** The state of matching a title with a metadata provider (Media manager filter). */
enum class MatchFilter(
    val code: String,
    val sql: String,
) {
    ALL("all", "TRUE"),
    MATCHED("matched", "m.provider_id IS NOT NULL"),
    UNMATCHED("unmatched", "(m.item_id IS NULL OR m.provider_id IS NULL)"),
    MISMATCH(
        "mismatch",
        "(m.provider_id IS NOT NULL AND i.year IS NOT NULL AND (m.fields ->> 'year') IS NOT NULL " +
            "AND abs(i.year - (m.fields ->> 'year')::int) > 1)",
    ),
    NO_NFO("nonfo", "i.metadata_from <> 'nfo'"),
    MANUAL("manual", "COALESCE(m.manual, FALSE)"),
    ;

    companion object {
        fun of(code: String?) = entries.firstOrNull { it.code == code } ?: ALL
    }
}

/** A title in the Media manager: local data and what the server matched it with. */
data class MediaManagerRow(
    val summary: ItemSummary,
    val localTitle: String,
    val localYear: Int?,
    /** nfo | filename */
    val source: String,
    val provider: String?,
    val providerId: String?,
    val manual: Boolean,
    val matchedTitle: String?,
    val matchedYear: Int?,
)

/** The Media manager: the library's movies and series with their matching state. */
class MediaManagerQueries(
    private val dataSource: DataSource,
) {
    /** Library title counts by filter. */
    fun counts(libraryId: Long): Map<MatchFilter, Int> =
        dataSource.connection.use { c ->
            val columns = MatchFilter.entries.joinToString(", ") { "count(*) FILTER (WHERE ${it.sql})" }
            val sql = "SELECT $columns FROM item i LEFT JOIN item_provider_metadata m ON m.item_id = i.id WHERE $SCOPE"
            c.prepareStatement(sql).use { st ->
                st.setLong(1, libraryId)
                st.executeQuery().use { rs ->
                    rs.next()
                    MatchFilter.entries.mapIndexed { n, f -> f to rs.getInt(n + 1) }.toMap()
                }
            }
        }

    /** A page of library titles by filter and search text (in the local and the matched title). */
    fun items(
        libraryId: Long,
        filter: MatchFilter,
        query: String?,
        limit: Int,
        offset: Int,
    ): List<MediaManagerRow> =
        dataSource.connection.use { c ->
            val search = if (query.isNullOrBlank()) "" else " AND (i.title ILIKE ? OR m.fields ->> 'title' ILIKE ?)"
            c
                .prepareStatement(
                    ITEM_SUMMARY_SQL.replace(" FROM item i", "") +
                        ", i.title AS local_title, i.year AS local_year, i.metadata_from, m.provider, m.provider_id, " +
                        "COALESCE(m.manual, FALSE) AS manual, m.fields ->> 'title' AS matched_title, m.fields ->> 'year' AS matched_year " +
                        "FROM item i LEFT JOIN item_provider_metadata m ON m.item_id = i.id " +
                        "WHERE $SCOPE AND ${filter.sql}$search ORDER BY i.sort_title COLLATE ${SortCollation.sql}, i.id LIMIT ? OFFSET ?",
                ).use { st ->
                    var n = 0
                    st.setLong(++n, libraryId)
                    if (search.isNotEmpty()) {
                        st.setString(++n, "%$query%")
                        st.setString(++n, "%$query%")
                    }
                    st.setInt(++n, limit)
                    st.setInt(++n, offset)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    MediaManagerRow(
                                        rs.toSummary(),
                                        rs.getString("local_title"),
                                        rs.getInt("local_year").takeUnless { rs.wasNull() },
                                        rs.getString("metadata_from"),
                                        rs.getString("provider"),
                                        rs.getString("provider_id"),
                                        rs.getBoolean("manual"),
                                        rs.getString("matched_title"),
                                        rs.getString("matched_year")?.toIntOrNull(),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    private companion object {
        const val SCOPE = "i.library_id = ? AND i.kind IN ('movie', 'series')"
    }
}
