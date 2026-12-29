/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import javax.sql.DataSource

/**
 * A random selection of library titles: the home page intro (only with a background) and the library tile image
 * (only with an image) – from the whole library, not just the newest.
 */
class RandomQueries(
    private val dataSource: DataSource,
) {
    fun random(
        libraryId: Long,
        limit: Int,
        withBackdrop: Boolean,
    ): List<ItemSummary> =
        dataSource.connection
            .use { c ->
                c
                    .prepareStatement(
                        "$ITEM_SUMMARY_SQL WHERE i.library_id = ? AND i.parent_id IS NULL AND i.kind IN ($KINDS) " +
                            "ORDER BY random() LIMIT ?",
                    ).use { st ->
                        st.setLong(1, libraryId)
                        // with a margin: some titles have no image
                        st.setInt(2, limit * RESERVE)
                        st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSummary()) } }
                    }
            }.filter { if (withBackdrop) it.identified && it.backdrop != null else it.image != null }
            .take(limit)

    /** Films of the libraries with the path of their first file, in random order (cinema mode). */
    fun moviePaths(libraryIds: Collection<Long>): List<Pair<Long, String>> {
        if (libraryIds.isEmpty()) return emptyList()
        return dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT i.id, min(f.path) FROM item i JOIN media_file f ON f.item_id = i.id " +
                        "WHERE i.kind = 'movie' AND i.library_id = ANY(?) GROUP BY i.id ORDER BY random()",
                ).use { st ->
                    st.setArray(1, c.createArrayOf("bigint", libraryIds.toTypedArray()))
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1) to rs.getString(2)) } }
                }
        }
    }

    /** Episodes under a series or season (for "mark all as watched"). */
    fun episodes(itemId: Long): List<Long> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT e.id FROM item e LEFT JOIN item s ON s.id = e.parent_id WHERE e.kind = 'episode' " +
                        "AND (e.parent_id = ? OR s.parent_id = ?)",
                ).use { st ->
                    st.setLong(1, itemId)
                    st.setLong(2, itemId)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
                }
        }

    private companion object {
        const val KINDS = "'movie', 'series', 'video', 'audiobook', 'artist', 'album', 'book', 'photo'"
        const val RESERVE = 4
    }
}
