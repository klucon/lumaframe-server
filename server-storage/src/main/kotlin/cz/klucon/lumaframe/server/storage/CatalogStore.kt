/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Timestamp
import java.time.Instant
import javax.sql.DataSource

/** An item file to store. */
data class CatalogFile(
    val path: String,
    val size: Long,
    val modified: Instant,
    val version: String?,
    val part: Int,
)

/** A field with its origin: value as JSON. */
data class CatalogField(
    val json: String,
    val source: String,
)

data class CatalogPerson(
    val kind: String,
    val name: String,
    val role: String?,
    val imagePath: String?,
)

data class CatalogSubtitle(
    val path: String,
    val language: String?,
    val forced: Boolean,
    val sdh: Boolean,
    val format: String,
)

/** An item to store; [parentPath] refers to the parent in the same batch (season → series, episode → season). */
data class CatalogEntry(
    val kind: String,
    val path: String,
    val parentPath: String?,
    val title: String,
    val year: Int?,
    val originalTitle: String?,
    val plot: String?,
    val season: Int?,
    val episode: Int?,
    val episodeEnd: Int?,
    val identified: Boolean,
    val fromNfo: Boolean,
    val ids: Map<String, String>,
    val images: Map<String, String>,
    val files: List<CatalogFile>,
    val fields: Map<String, CatalogField> = emptyMap(),
    val people: List<CatalogPerson> = emptyList(),
    val subtitles: List<CatalogSubtitle> = emptyList(),
    val issues: Map<String, String> = emptyMap(),
    val genres: Map<String, String> = emptyMap(),
)

/** Library scan state. */
data class ScanStatus(
    val id: Long,
    val libraryId: Long,
    val state: String,
    val filesSeen: Int,
    val itemsFound: Int,
    val itemsRemoved: Int,
    val error: String?,
    val createdAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
    /** Folders of an incremental scan; null = a full scan. */
    val paths: List<String>? = null,
)

/** Library item counts by kind. */
data class LibraryCounts(
    val movies: Int,
    val series: Int,
    val episodes: Int,
    val videos: Int,
    val unidentified: Int,
    val audiobooks: Int = 0,
    val artists: Int = 0,
    val albums: Int = 0,
    val tracks: Int = 0,
    val books: Int = 0,
    val photos: Int = 0,
)

/** The book count column in [CatalogStore.counts] (the other columns are in query order). */
private const val COUNT_BOOKS = 11
private const val COUNT_PHOTOS = 12

/**
 * The media catalog in PostgreSQL. The scan writes in batches in short transactions (concurrently with client reads),
 * each batch level is one `INSERT … SELECT FROM unnest(…)` statement; after the scan the items
 * the scan did not see are deleted ([removeUnseen]).
 */
class CatalogStore(
    private val dataSource: DataSource,
) {
    // --- items ---

    fun counts(): Map<Long, LibraryCounts> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT library_id, count(*) FILTER (WHERE kind = 'movie'), count(*) FILTER (WHERE kind = 'series'), " +
                        "count(*) FILTER (WHERE kind = 'episode'), count(*) FILTER (WHERE kind = 'video'), " +
                        "count(*) FILTER (WHERE NOT identified), count(*) FILTER (WHERE kind = 'audiobook'), " +
                        "count(*) FILTER (WHERE kind = 'artist'), count(*) FILTER (WHERE kind = 'album'), " +
                        "count(*) FILTER (WHERE kind = 'track'), count(*) FILTER (WHERE kind = 'book'), " +
                        "count(*) FILTER (WHERE kind = 'photo') FROM item GROUP BY library_id",
                ).use { st ->
                    st.executeQuery().use { rs ->
                        buildMap {
                            while (rs.next()) {
                                put(
                                    rs.getLong(1),
                                    LibraryCounts(
                                        rs.getInt(2),
                                        rs.getInt(3),
                                        rs.getInt(4),
                                        rs.getInt(5),
                                        rs.getInt(6),
                                        rs.getInt(7),
                                        rs.getInt(8),
                                        rs.getInt(9),
                                        rs.getInt(10),
                                        rs.getInt(COUNT_BOOKS),
                                        rs.getInt(COUNT_PHOTOS),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    fun itemCount(libraryId: Long): Int =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT count(*) FROM item WHERE library_id = ?").use { st ->
                st.setLong(1, libraryId)
                st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
        }

    /**
     * Stores a batch of items of the scan [scanId]. Levels are written in turn (series/movies → seasons → episodes) so the
     * parents have an id; the added time (added_at) stays from the first scan.
     */
    fun upsert(
        libraryId: Long,
        scanId: Long,
        entries: List<CatalogEntry>,
    ) {
        if (entries.isEmpty()) return
        val byPath = entries.associateBy { it.path }
        transaction { c ->
            // id by path within the batch (paths are unique in the library across kinds)
            val ids = mutableMapOf<String, Long>()
            val fresh = mutableSetOf<Long>()
            for (level in entries.groupBy { depth(it, byPath) }.toSortedMap().values) {
                for ((path, id, inserted) in upsertLevel(c, libraryId, scanId, level, ids)) {
                    ids[path] = id
                    if (inserted) fresh += id
                }
            }
            val itemIds = entries.map { ids.getValue(it.path) }
            // Newly inserted items have no older rows – deleting is skipped for them (on fresh tables without statistics
            // the planner would choose a sequential scan and the first scan of a large library would slow down with every batch).
            replaceChildren(c, entries, itemIds, itemIds.filter { it !in fresh })
        }
    }

    /** Deletes library items the scan [scanId] did not see (the files disappeared). Returns the count. */
    fun removeUnseen(
        libraryId: Long,
        scanId: Long,
    ): Int =
        transaction { c ->
            carryUserData(c, libraryId, scanId)
            MappedSeasons.place(c)
            MovedItems.detach(c, "i.library_id = ? AND i.seen_scan <> ?") { st ->
                st.setLong(1, libraryId)
                st.setLong(2, scanId)
            }
            val top =
                c.prepareStatement("DELETE FROM item WHERE library_id = ? AND seen_scan <> ? AND parent_id IS NULL").use { st ->
                    st.setLong(1, libraryId)
                    st.setLong(2, scanId)
                    st.executeUpdate()
                }
            val nested =
                c.prepareStatement("DELETE FROM item WHERE library_id = ? AND seen_scan <> ?").use { st ->
                    st.setLong(1, libraryId)
                    st.setLong(2, scanId)
                    st.executeUpdate()
                }
            if (MovedItems.reattach(c) > 0) MappedSeasons.place(c)
            top + nested
        }

    /**
     * Deletes unseen items only under the folders of an incremental scan (an item in the given folder or below it,
     * including helper season paths "folder#S1"). Nothing outside these folders is deleted.
     */
    fun removeUnseenUnder(
        libraryId: Long,
        scanId: Long,
        folders: List<String>,
    ): Int {
        if (folders.isEmpty()) return 0
        val patterns =
            folders.flatMap { f ->
                val e = f.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
                listOf("$e/%", "$e#%")
            }
        return transaction { c ->
            carryUserData(c, libraryId, scanId)
            MappedSeasons.place(c)
            val bind = { st: PreparedStatement ->
                st.setLong(1, libraryId)
                st.setLong(2, scanId)
                st.setArray(3, c.createArrayOf("text", folders.toTypedArray()))
                st.setArray(4, c.createArrayOf("text", patterns.toTypedArray()))
            }
            val doomed = "i.library_id = ? AND i.seen_scan <> ? AND (i.path = ANY (?) OR i.path LIKE ANY (?))"
            MovedItems.detach(c, doomed, bind)
            val removed =
                c.prepareStatement("DELETE FROM item i WHERE $doomed").use { st ->
                    bind(st)
                    st.executeUpdate()
                }
            if (MovedItems.reattach(c) > 0) MappedSeasons.place(c)
            removed
        }
    }

    /**
     * An item with the same path but a different kind (for example video → episode after a library type change) is a new item and the old
     * one is deleted. Before deletion, watch status, favourites and playback history move to the new one so they are not lost.
     */
    private fun carryUserData(
        c: Connection,
        libraryId: Long,
        scanId: Long,
    ) {
        val moved =
            "WITH moved AS (SELECT o.id AS old_id, n.id AS new_id FROM item o JOIN item n ON n.library_id = o.library_id " +
                "AND n.path = o.path AND n.id <> o.id AND n.seen_scan = ? WHERE o.library_id = ? AND o.seen_scan <> ?) "
        val unique =
            "NOT EXISTS (SELECT 1 FROM %1\$s x WHERE x.user_id = t.user_id " +
                "AND COALESCE(x.profile_id, 0) = COALESCE(t.profile_id, 0) AND x.item_id = m.new_id)"
        for ((table, keyed) in listOf("user_item_data" to true, "favorite" to true, "playback_history" to false)) {
            val guard = if (keyed) " AND " + unique.format(table) else ""
            c.prepareStatement("${moved}UPDATE $table t SET item_id = m.new_id FROM moved m WHERE t.item_id = m.old_id$guard").use { st ->
                st.setLong(1, scanId)
                st.setLong(2, libraryId)
                st.setLong(3, scanId)
                st.executeUpdate()
            }
        }
    }

    private fun depth(
        entry: CatalogEntry,
        byPath: Map<String, CatalogEntry>,
    ): Int {
        var d = 0
        var parent = entry.parentPath
        while (parent != null && d < MAX_DEPTH) {
            d++
            parent = byPath[parent]?.parentPath
        }
        return d
    }

    private fun upsertLevel(
        c: Connection,
        libraryId: Long,
        scanId: Long,
        level: List<CatalogEntry>,
        parents: Map<String, Long>,
    ): List<Triple<String, Long, Boolean>> {
        val parentIds = level.map { e -> e.parentPath?.let { parents[it] } }
        val sql =
            """
            INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, original_title, year, plot,
                              season_number, episode_number, episode_end, identified, metadata_from, seen_scan)
            SELECT ?, u.parent_id, u.kind, u.path, u.title, u.title, u.original_title, u.year, u.plot,
                   u.season, u.episode, u.episode_end, u.identified, u.metadata_from, ?
            FROM unnest(?::bigint[], ?::text[], ?::text[], ?::text[], ?::text[], ?::integer[], ?::text[],
                        ?::integer[], ?::integer[], ?::integer[], ?::boolean[], ?::text[])
                 AS u(parent_id, kind, path, title, original_title, year, plot, season, episode, episode_end, identified, metadata_from)
            ON CONFLICT (library_id, kind, path) DO UPDATE SET
                parent_id = EXCLUDED.parent_id,
                title = CASE WHEN $LOCKED 'title') OR $FROM_TAG THEN item.title ELSE EXCLUDED.title END,
                sort_title = CASE WHEN $LOCKED 'title') OR $FROM_TAG THEN item.sort_title ELSE EXCLUDED.sort_title END,
                original_title = CASE WHEN $LOCKED 'originalTitle') THEN item.original_title ELSE EXCLUDED.original_title END,
                year = CASE WHEN $LOCKED 'year') THEN item.year ELSE EXCLUDED.year END,
                plot = CASE WHEN $LOCKED 'plot') THEN item.plot ELSE EXCLUDED.plot END,
                season_number = CASE WHEN $FROM_TAG THEN item.season_number ELSE EXCLUDED.season_number END,
                episode_number = CASE WHEN $FROM_TAG THEN item.episode_number ELSE EXCLUDED.episode_number END,
                episode_end = EXCLUDED.episode_end, identified = EXCLUDED.identified,
                metadata_from = CASE WHEN $FROM_TAG THEN item.metadata_from ELSE EXCLUDED.metadata_from END, seen_scan = EXCLUDED.seen_scan,
                updated_at = CASE WHEN (item.title, item.year, item.plot, item.identified)
                                       IS DISTINCT FROM (EXCLUDED.title, EXCLUDED.year, EXCLUDED.plot, EXCLUDED.identified)
                                  THEN now() ELSE item.updated_at END
            RETURNING id, kind, path, (xmax = 0) AS inserted
            """.trimIndent()
        return c.prepareStatement(sql).use { st ->
            var i = 1
            st.setLong(i++, libraryId)
            st.setLong(i++, scanId)
            st.setArray(i++, c.createArrayOf("bigint", parentIds.toTypedArray()))
            for (values in listOf(level.map { it.kind }, level.map { it.path }, level.map { it.title }, level.map { it.originalTitle })) {
                st.setArray(i++, c.createArrayOf("text", values.toTypedArray()))
            }
            st.setArray(i++, c.createArrayOf("integer", level.map { it.year }.toTypedArray()))
            st.setArray(i++, c.createArrayOf("text", level.map { it.plot }.toTypedArray()))
            for (values in listOf(level.map { it.season }, level.map { it.episode }, level.map { it.episodeEnd })) {
                st.setArray(i++, c.createArrayOf("integer", values.toTypedArray()))
            }
            st.setArray(i++, c.createArrayOf("boolean", level.map { it.identified }.toTypedArray()))
            st.setArray(i, c.createArrayOf("text", level.map { if (it.fromNfo) "nfo" else "filename" }.toTypedArray()))
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(Triple(rs.getString(3), rs.getLong(1), rs.getBoolean(4))) } }
        }
    }

    /** Files, external IDs and images of the batch items are replaced with the current state from disk. */
    private fun replaceChildren(
        c: Connection,
        entries: List<CatalogEntry>,
        itemIds: List<Long>,
        existingIds: List<Long>,
    ) {
        if (existingIds.isNotEmpty()) {
            val idArray = c.createArrayOf("bigint", existingIds.toTypedArray())
            for (table in listOf("external_id", "item_image", "item_issue", "item_person", "item_genre")) {
                c.prepareStatement("DELETE FROM $table WHERE item_id = ANY (?)").use { st ->
                    st.setArray(1, idArray)
                    st.executeUpdate()
                }
            }
            deleteGoneSubtitles(c, entries, idArray)
            deleteGoneFields(c, entries, itemIds, idArray)
        }
        insertFiles(c, entries, itemIds, existingIds)
        insertPairs(
            c,
            "external_id",
            "provider",
            "value",
            entries.zip(itemIds).flatMap { (e, id) ->
                e.ids.map { Triple(id, it.key, it.value) }
            },
        )
        insertPairs(
            c,
            "item_image",
            "kind",
            "path",
            entries.zip(itemIds).flatMap { (e, id) ->
                e.images.map { Triple(id, it.key, it.value) }
            },
        )
        insertPairs(
            c,
            "item_issue",
            "code",
            "detail",
            entries.zip(itemIds).flatMap { (e, id) ->
                e.issues.map { Triple(id, it.key, it.value) }
            },
        )
        insertPairs(
            c,
            "item_genre",
            "genre",
            "label",
            entries.zip(itemIds).flatMap { (e, id) ->
                e.genres.map { Triple(id, it.key, it.value) }
            },
        )
        insertFields(c, entries, itemIds)
        insertPeople(c, entries, itemIds)
        insertSubtitles(c, entries, itemIds)
    }

    /** Item files: vanished ones are deleted, the others inserted or updated (a file may move to another item). */
    private fun insertFiles(
        c: Connection,
        entries: List<CatalogEntry>,
        itemIds: List<Long>,
        existingIds: List<Long>,
    ) {
        val files = entries.zip(itemIds).flatMap { (e, id) -> e.files.map { id to it } }
        if (existingIds.isNotEmpty()) {
            c.prepareStatement("DELETE FROM media_file WHERE item_id = ANY (?) AND NOT (path = ANY (?))").use { st ->
                st.setArray(1, c.createArrayOf("bigint", existingIds.toTypedArray()))
                st.setArray(2, c.createArrayOf("text", files.map { it.second.path }.toTypedArray()))
                st.executeUpdate()
            }
        }
        if (files.isNotEmpty()) {
            c
                .prepareStatement(
                    "INSERT INTO media_file (item_id, path, size_bytes, modified_at, version, part) " +
                        "SELECT * FROM unnest(?::bigint[], ?::text[], ?::bigint[], ?::timestamptz[], ?::text[], ?::integer[]) " +
                        "ON CONFLICT (path) DO UPDATE SET item_id = EXCLUDED.item_id, size_bytes = EXCLUDED.size_bytes, " +
                        "modified_at = EXCLUDED.modified_at, version = EXCLUDED.version, part = EXCLUDED.part",
                ).use { st ->
                    st.setArray(1, c.createArrayOf("bigint", files.map { it.first }.toTypedArray()))
                    st.setArray(2, c.createArrayOf("text", files.map { it.second.path }.toTypedArray()))
                    st.setArray(3, c.createArrayOf("bigint", files.map { it.second.size }.toTypedArray()))
                    st.setArray(4, c.createArrayOf("timestamptz", files.map { Timestamp.from(it.second.modified) }.toTypedArray()))
                    st.setArray(5, c.createArrayOf("text", files.map { it.second.version }.toTypedArray()))
                    st.setArray(6, c.createArrayOf("integer", files.map { it.second.part }.toTypedArray()))
                    st.executeUpdate()
                }
        }
    }

    /**
     * Fields with their origin, updated in place: only changed values are written (the metadata history records real
     * changes); locked fields (user edits) stay unchanged.
     */
    private fun insertFields(
        c: Connection,
        entries: List<CatalogEntry>,
        itemIds: List<Long>,
    ) {
        val rows = entries.zip(itemIds).flatMap { (e, id) -> e.fields.map { (name, f) -> listOf(id, name, f.json, f.source) } }
        if (rows.isEmpty()) return
        c
            .prepareStatement(
                "INSERT INTO item_field AS f (item_id, field, value, source) " +
                    "SELECT u.id, u.field, u.value::jsonb, u.source FROM unnest(?::bigint[], ?::text[], ?::text[], ?::text[]) " +
                    "AS u(id, field, value, source) ON CONFLICT (item_id, field) DO UPDATE " +
                    "SET value = EXCLUDED.value, source = EXCLUDED.source " +
                    "WHERE NOT f.locked AND (f.value, f.source) IS DISTINCT FROM (EXCLUDED.value, EXCLUDED.source)",
            ).use { st ->
                for (col in 0..3) {
                    st.setArray(col + 1, c.createArrayOf(if (col == 0) "bigint" else "text", rows.map { it[col] }.toTypedArray<Any>()))
                }
                st.executeUpdate()
            }
    }

    private fun insertPeople(
        c: Connection,
        entries: List<CatalogEntry>,
        itemIds: List<Long>,
    ) {
        val rows = entries.zip(itemIds).flatMap { (e, id) -> e.people.mapIndexed { i, p -> Triple(id, i, p) } }
        if (rows.isEmpty()) return
        c
            .prepareStatement(
                "INSERT INTO item_person (item_id, kind, ord, name, role, image_path) " +
                    "SELECT * FROM unnest(?::bigint[], ?::text[], ?::integer[], ?::text[], ?::text[], ?::text[]) ON CONFLICT DO NOTHING",
            ).use { st ->
                st.setArray(1, c.createArrayOf("bigint", rows.map { it.first }.toTypedArray()))
                st.setArray(2, c.createArrayOf("text", rows.map { it.third.kind }.toTypedArray()))
                st.setArray(3, c.createArrayOf("integer", rows.map { it.second }.toTypedArray()))
                st.setArray(4, c.createArrayOf("text", rows.map { it.third.name }.toTypedArray()))
                st.setArray(5, c.createArrayOf("text", rows.map { it.third.role }.toTypedArray()))
                st.setArray(6, c.createArrayOf("text", rows.map { it.third.imagePath }.toTypedArray()))
                st.executeUpdate()
            }
    }

    private fun insertSubtitles(
        c: Connection,
        entries: List<CatalogEntry>,
        itemIds: List<Long>,
    ) {
        val rows = entries.zip(itemIds).flatMap { (e, id) -> e.subtitles.map { id to it } }
        if (rows.isEmpty()) return
        c
            .prepareStatement(
                "INSERT INTO subtitle_file (item_id, path, language, forced, sdh, format) " +
                    "SELECT * FROM unnest(?::bigint[], ?::text[], ?::text[], ?::boolean[], ?::boolean[], ?::text[]) " +
                    "ON CONFLICT (path) DO UPDATE SET item_id = EXCLUDED.item_id, language = EXCLUDED.language, " +
                    "forced = EXCLUDED.forced, sdh = EXCLUDED.sdh, format = EXCLUDED.format",
            ).use { st ->
                st.setArray(1, c.createArrayOf("bigint", rows.map { it.first }.toTypedArray()))
                st.setArray(2, c.createArrayOf("text", rows.map { it.second.path }.toTypedArray()))
                st.setArray(3, c.createArrayOf("text", rows.map { it.second.language }.toTypedArray()))
                st.setArray(4, c.createArrayOf("boolean", rows.map { it.second.forced }.toTypedArray()))
                st.setArray(5, c.createArrayOf("boolean", rows.map { it.second.sdh }.toTypedArray()))
                st.setArray(6, c.createArrayOf("text", rows.map { it.second.format }.toTypedArray()))
                st.executeUpdate()
            }
    }

    private fun insertPairs(
        c: Connection,
        table: String,
        keyColumn: String,
        valueColumn: String,
        rows: List<Triple<Long, String, String>>,
    ) {
        if (rows.isEmpty()) return
        c
            .prepareStatement(
                "INSERT INTO $table (item_id, $keyColumn, $valueColumn) " +
                    "SELECT * FROM unnest(?::bigint[], ?::text[], ?::text[]) ON CONFLICT DO NOTHING",
            ).use { st ->
                st.setArray(1, c.createArrayOf("bigint", rows.map { it.first }.toTypedArray()))
                st.setArray(2, c.createArrayOf("text", rows.map { it.second }.toTypedArray()))
                st.setArray(3, c.createArrayOf("text", rows.map { it.third }.toTypedArray()))
                st.executeUpdate()
            }
    }

    private fun <T> transaction(block: (Connection) -> T): T =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                block(c).also { c.commit() }
            } catch (e: java.sql.SQLException) {
                c.rollback()
                throw e
            }
        }

    private companion object {
        const val MAX_DEPTH = 8

        /** A track with tags from the analysis: a repeated scan from the file name does not overwrite them. */
        const val FROM_TAG = "(item.metadata_from = 'tag' AND EXCLUDED.metadata_from = 'filename')"

        /** The start of the "field is locked" condition (the field name and the bracket are appended). */
        const val LOCKED = "EXISTS (SELECT 1 FROM item_field f WHERE f.item_id = item.id AND f.locked AND f.field ="
    }
}

/** Fields the scan no longer found (not locked ones) are deleted; the others are updated in place by insertFields. */
private fun deleteGoneFields(
    c: Connection,
    entries: List<CatalogEntry>,
    itemIds: List<Long>,
    existing: java.sql.Array,
) {
    val pairs = entries.zip(itemIds).flatMap { (e, id) -> e.fields.keys.map { id to it } }
    c
        .prepareStatement(
            "DELETE FROM item_field f WHERE f.item_id = ANY (?) AND NOT f.locked AND NOT EXISTS " +
                "(SELECT 1 FROM unnest(?::bigint[], ?::text[]) AS u(id, field) WHERE u.id = f.item_id AND u.field = f.field)",
        ).use { st ->
            st.setArray(1, existing)
            st.setArray(2, c.createArrayOf("bigint", pairs.map { it.first }.toTypedArray()))
            st.setArray(3, c.createArrayOf("text", pairs.map { it.second }.toTypedArray()))
            st.executeUpdate()
        }
}

/** Subtitles are only updated (upsert by path) – only vanished ones are deleted so their IDs stay stable. */
private fun deleteGoneSubtitles(
    c: Connection,
    entries: List<CatalogEntry>,
    itemIds: java.sql.Array,
) {
    val paths = entries.flatMap { e -> e.subtitles.map { it.path } }
    c.prepareStatement("DELETE FROM subtitle_file WHERE item_id = ANY (?) AND path <> ALL (?)").use { st ->
        st.setArray(1, itemIds)
        st.setArray(2, c.createArrayOf("text", paths.toTypedArray()))
        st.executeUpdate()
    }
}
