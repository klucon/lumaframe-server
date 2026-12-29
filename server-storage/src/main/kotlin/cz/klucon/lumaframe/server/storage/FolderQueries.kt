/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import java.text.Collator
import java.util.Locale
import javax.sql.DataSource

/** A subfolder: name, number of files in it (including deeper) and the newest item (for the preview). */
data class FolderEntry(
    val name: String,
    val path: String,
    val count: Int,
    val newest: ItemSummary?,
)

data class FolderPage(
    val path: String,
    val folders: List<FolderEntry>,
    val items: List<ItemSummary>,
    val total: Int,
)

/**
 * Browsing the library by folders (for example YouTube: folder = channel). The library's root folders form one
 * tree; the path is relative to them, so it is impossible to get out of the library and the client never sees the real
 * paths on disk.
 */
class FolderQueries(
    private val dataSource: DataSource,
) {
    /** The photo timeline. */
    val timeline = PhotoTimelineQueries(dataSource)

    /** Memories in photos. */
    val memories = PhotoMemoriesQueries(dataSource)

    /**
     * Contents of the folder [path]: subfolders (sorted by name) and files. [recursive] = files from all
     * subfolders too (for example all videos of a channel). Files from the newest, paged through [offset] and [limit].
     */
    fun browse(
        libraryId: Long,
        path: String,
        recursive: Boolean,
        offset: Int,
        limit: Int,
    ): FolderPage? {
        val relative = normalize(path) ?: return null
        return dataSource.connection.use { c ->
            val roots = roots(c, libraryId)
            if (roots.isEmpty()) return@use null
            val prefixes = roots.map { root -> (root.trimEnd('/') + "/" + relative).trimEnd('/') + "/" }.toTypedArray()
            val folders = subfolders(c, libraryId, prefixes, relative)
            val depth = if (recursive) "" else " AND strpos(substr(i.path, length(p.prefix) + 1), '/') = 0"
            val from =
                "FROM item i JOIN unnest(?::text[]) AS p(prefix) ON starts_with(i.path, p.prefix) " +
                    "WHERE i.library_id = ? AND i.kind IN ($FILE_KINDS)$depth"
            val total =
                c.prepareStatement("SELECT count(*) $from").use { st ->
                    st.setArray(1, c.createArrayOf("text", prefixes))
                    st.setLong(2, libraryId)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                }
            val ids =
                c.prepareStatement("SELECT i.id $from ORDER BY $TAKEN NULLS LAST, i.added_at DESC, i.id DESC OFFSET ? LIMIT ?").use { st ->
                    st.setArray(1, c.createArrayOf("text", prefixes))
                    st.setLong(2, libraryId)
                    st.setInt(3, offset.coerceAtLeast(0))
                    st.setInt(4, limit)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
                }
            val summaries = summaries(c, ids + folders.mapNotNull { it.second })
            FolderPage(
                relative,
                folders.map { (entry, newest) -> entry.copy(newest = newest?.let(summaries::get)) },
                ids.mapNotNull(summaries::get),
                total,
            )
        }
    }

    /** The folder queue (channel): all files including subfolders, from the newest (as in the grid), or shuffled. */
    fun queue(
        libraryId: Long,
        path: String,
        shuffle: Boolean,
        limit: Int,
    ): List<ItemSummary>? {
        val relative = normalize(path) ?: return null
        return dataSource.connection.use { c ->
            val roots = roots(c, libraryId)
            if (roots.isEmpty()) return@use null
            val prefixes = roots.map { root -> (root.trimEnd('/') + "/" + relative).trimEnd('/') + "/" }.toTypedArray()
            val order = if (shuffle) "random()" else "i.added_at DESC, i.id DESC"
            val sql =
                "SELECT i.id FROM item i JOIN unnest(?::text[]) AS p(prefix) ON starts_with(i.path, p.prefix) " +
                    "WHERE i.library_id = ? AND i.kind IN ($FILE_KINDS) ORDER BY $order LIMIT ?"
            val ids =
                c.prepareStatement(sql).use { st ->
                    st.setArray(1, c.createArrayOf("text", prefixes))
                    st.setLong(2, libraryId)
                    st.setInt(3, limit)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
                }
            QueueQueries.ordered(c, ids.distinct())
        }
    }

    private fun roots(
        c: Connection,
        libraryId: Long,
    ): List<String> =
        c.prepareStatement("SELECT path FROM library_folder WHERE library_id = ? ORDER BY path").use { st ->
            st.setLong(1, libraryId)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }

    /** Subfolders = the first part of the remaining path of files that lie deeper than this folder. */
    private fun subfolders(
        c: Connection,
        libraryId: Long,
        prefixes: Array<String>,
        relative: String,
    ): List<Pair<FolderEntry, Long?>> {
        val sql =
            "SELECT split_part(substr(i.path, length(p.prefix) + 1), '/', 1) AS seg, count(*)::int AS n, " +
                "(array_agg(i.id ORDER BY i.added_at DESC, i.id DESC))[1] AS newest " +
                "FROM item i JOIN unnest(?::text[]) AS p(prefix) ON starts_with(i.path, p.prefix) " +
                "WHERE i.library_id = ? AND i.kind IN ($FILE_KINDS) AND strpos(substr(i.path, length(p.prefix) + 1), '/') > 0 " +
                "GROUP BY seg"
        val rows =
            c.prepareStatement(sql).use { st ->
                st.setArray(1, c.createArrayOf("text", prefixes))
                st.setLong(2, libraryId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val name = rs.getString("seg")
                            val path = if (relative.isEmpty()) name else "$relative/$name"
                            add(FolderEntry(name, path, rs.getInt("n"), null) to rs.getLong("newest").takeUnless { rs.wasNull() })
                        }
                    }
                }
            }
        val collator = Collator.getInstance(Locale.forLanguageTag("cs")).apply { strength = Collator.SECONDARY }
        return rows.sortedWith { a, b -> collator.compare(a.first.name, b.first.name) }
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
        /** Photos in an album by capture date; the others (videos) without a date after them from the newest. */
        private const val TAKEN = "(SELECT f.value #>> '{}' FROM item_field f WHERE f.item_id = i.id AND f.field = 'taken')"

        /** Item kinds that are a file (without series and seasons, those are folders themselves). */
        private const val FILE_KINDS = "'video', 'movie', 'episode', 'photo'"

        /** A relative path without "..", empty parts and control characters; null = invalid. */
        fun normalize(path: String): String? {
            val parts =
                path
                    .trim()
                    .trim('/')
                    .split('/')
                    .filter { it.isNotEmpty() }
            val valid = parts.none { it == ".." || it == "." || it.any { ch -> ch.code < SPACE } } && path.length <= MAX_PATH
            return if (valid) parts.joinToString("/") else null
        }

        private const val SPACE = 32
        private const val MAX_PATH = 1024
    }
}
