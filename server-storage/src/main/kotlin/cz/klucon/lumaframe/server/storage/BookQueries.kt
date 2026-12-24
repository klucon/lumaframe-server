/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import javax.sql.DataSource

/** A group of books: author or series, number of books and the book for the tile cover. */
data class BookGroup(
    val name: String,
    val count: Int,
    val coverItemId: Long?,
)

/** Browsing e-books by authors and series. */
class BookQueries(
    private val dataSource: DataSource,
) {
    /** Book authors in the library alphabetically. */
    fun authors(libraryId: Long): List<BookGroup> = groups(AUTHORS, libraryId)

    /** Book series in the library alphabetically. */
    fun series(libraryId: Long): List<BookGroup> = groups(SERIES, libraryId)

    /** The author's books: by series in order, then by title. */
    fun byAuthor(
        libraryId: Long,
        author: String,
    ): List<ItemSummary> =
        items(
            "EXISTS (SELECT 1 FROM item_person p WHERE p.item_id = i.id AND p.kind = 'author' AND p.name = ?)",
            libraryId,
            author,
        )

    /** Books of a series in order (`collectionIndex`), those without an order at the end by title. */
    fun bySeries(
        libraryId: Long,
        series: String,
    ): List<ItemSummary> =
        items(
            "EXISTS (SELECT 1 FROM item_field f WHERE f.item_id = i.id AND f.field = 'collection' AND f.value #>> '{}' = ?)",
            libraryId,
            series,
        )

    private fun groups(
        sql: String,
        libraryId: Long,
    ): List<BookGroup> =
        dataSource.connection.use { c ->
            c.prepareStatement(sql).use { st ->
                st.setLong(1, libraryId)
                st.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(BookGroup(rs.getString(1), rs.getInt(2), rs.getLong(3).takeIf { !rs.wasNull() })) }
                }
            }
        }

    private fun items(
        filter: String,
        libraryId: Long,
        value: String,
    ): List<ItemSummary> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "$ITEM_SUMMARY_SQL WHERE i.library_id = ? AND i.kind = 'book' AND $filter " +
                        "ORDER BY $SERIES_NAME NULLS LAST, $SERIES_INDEX NULLS LAST, " +
                        "i.sort_title COLLATE ${SortCollation.sql}, i.id LIMIT $MAX_ITEMS",
                ).use { st ->
                    st.setLong(1, libraryId)
                    st.setString(2, value)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSummary()) } }
                }
        }

    private companion object {
        const val MAX_ITEMS = 500
        val SERIES_NAME get() =
            "(SELECT f.value #>> '{}' FROM item_field f WHERE f.item_id = i.id AND f.field = 'collection') COLLATE ${SortCollation.sql}"

        // a non-numeric position in a series (for example "1a") must not break the query
        const val SERIES_INDEX =
            "(SELECT CASE WHEN f.value #>> '{}' ~ '^[0-9]+(\\.[0-9]+)?$' THEN (f.value #>> '{}')::numeric END " +
                "FROM item_field f WHERE f.item_id = i.id AND f.field = 'collectionIndex')"

        /** Tile cover: the first book (by series and title) that has an image. */
        const val COVER =
            "(SELECT b.id FROM item b JOIN item_image im ON im.item_id = b.id AND im.kind = 'poster' " +
                "WHERE b.id = ANY (array_agg(i.id)) ORDER BY b.sort_title LIMIT 1)"
        val AUTHORS get() =
            "SELECT p.name, count(DISTINCT i.id)::int, $COVER FROM item i JOIN item_person p ON p.item_id = i.id AND p.kind = 'author' " +
                "WHERE i.library_id = ? AND i.kind = 'book' GROUP BY p.name ORDER BY p.name COLLATE ${SortCollation.sql}"
        val SERIES get() =
            "SELECT f.value #>> '{}', count(*)::int, $COVER FROM item i JOIN item_field f ON f.item_id = i.id AND f.field = 'collection' " +
                "WHERE i.library_id = ? AND i.kind = 'book' GROUP BY f.value #>> '{}' ORDER BY (f.value #>> '{}') COLLATE ${SortCollation.sql}"
    }
}
