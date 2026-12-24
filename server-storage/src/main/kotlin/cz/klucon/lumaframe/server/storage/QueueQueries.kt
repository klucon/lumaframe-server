/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import javax.sql.DataSource

/** Where the queue is composed from. */
sealed interface QueueSource {
    /** The whole library (movies, episodes, videos) – sorted by title, for series by season and episode. */
    data class Library(
        val libraryId: Long,
    ) : QueueSource

    /** A series (all seasons) or a season; episodes in order season → episode. */
    data class Item(
        val itemId: Long,
    ) : QueueSource
}

/**
 * The play queue: playable items (they have a file) in order, or shuffled. The folder queue
 * (YouTube channel) is in [FolderQueries.queue].
 */
class QueueQueries(
    private val dataSource: DataSource,
) {
    /** The item's library (for access control); null = the item does not exist. */
    fun libraryOf(itemId: Long): Long? =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT library_id FROM item WHERE id = ?").use { st ->
                st.setLong(1, itemId)
                st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
            }
        }

    /** Item summaries in the order of [ids] (for example for "now playing"). */
    fun summaries(ids: List<Long>): List<ItemSummary> = dataSource.connection.use { c -> ordered(c, ids) }

    fun queue(
        source: QueueSource,
        shuffle: Boolean,
        limit: Int,
    ): List<ItemSummary> =
        dataSource.connection.use { c ->
            val (where, param) =
                when (source) {
                    is QueueSource.Library -> "i.library_id = ?" to source.libraryId
                    // an episode directly under the series, an episode in a season of the series, or an episode of the season
                    is QueueSource.Item -> "(i.parent_id = ? OR s.parent_id = ?)" to source.itemId
                }
            val order =
                if (shuffle) {
                    "random()"
                } else {
                    "COALESCE(sr.sort_title, s.sort_title, i.sort_title) COLLATE ${SortCollation.sql}, " +
                        "COALESCE(i.season_number, s.season_number) NULLS LAST, i.episode_number NULLS LAST, i.sort_title COLLATE ${SortCollation.sql}, i.id"
                }
            val sql =
                "SELECT i.id FROM item i LEFT JOIN item s ON s.id = i.parent_id LEFT JOIN item sr ON sr.id = s.parent_id " +
                    "WHERE $where AND i.kind IN ('movie', 'episode', 'video', 'audiobook', 'track') " +
                    "AND EXISTS (SELECT 1 FROM media_file m WHERE m.item_id = i.id) ORDER BY $order LIMIT ?"
            val ids =
                c.prepareStatement(sql).use { st ->
                    var n = 1
                    st.setLong(n++, param)
                    if (source is QueueSource.Item) st.setLong(n++, param)
                    st.setInt(n, limit)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
                }
            ordered(c, ids)
        }

    companion object {
        /** Item summaries in the same order as [ids]. */
        internal fun ordered(
            c: Connection,
            ids: List<Long>,
        ): List<ItemSummary> {
            if (ids.isEmpty()) return emptyList()
            val byId =
                c.prepareStatement("$ITEM_SUMMARY_SQL WHERE i.id = ANY (?)").use { st ->
                    st.setArray(1, c.createArrayOf("bigint", ids.toTypedArray()))
                    st.executeQuery().use { rs -> buildMap { while (rs.next()) rs.toSummary().let { put(it.id, it) } } }
                }
            return ids.mapNotNull(byId::get)
        }
    }
}
