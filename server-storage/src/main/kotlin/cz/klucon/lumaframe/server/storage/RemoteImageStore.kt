/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import javax.sql.DataSource

/** An item missing images (none from the scan, or only a reference to an embedded cover that may not exist). */
data class ImageCandidate(
    val itemId: Long,
    val kind: String,
    val title: String,
    val year: Int?,
    val creator: String?,
    /** IDs in databases (tmdb, imdb, tvdb …). */
    val ids: Map<String, String>,
    /** Missing image kind → the current path from the index (for example a reference to an embedded cover) or null. */
    val missing: Map<String, String?>,
)

/** Images downloaded by add-ons – next to images from the scan, which always take priority. */
class RemoteImageStore(
    private val dataSource: DataSource,
) {
    /**
     * Library items missing images per [wanted] (item kind → image kinds) that the add-on has not tried yet,
     * or tried more than 30 days ago without a result. A "landscape" image also stands in for the background.
     */
    fun candidates(
        libraryId: Long,
        wanted: Map<String, List<String>>,
        limit: Int,
    ): List<ImageCandidate> {
        val pairs = wanted.flatMap { (item, images) -> images.map { item to it } }
        return dataSource.connection.use { c ->
            c.prepareStatement(CANDIDATES).use { st ->
                st.setArray(1, c.createArrayOf("text", pairs.map { it.first }.toTypedArray()))
                st.setArray(2, c.createArrayOf("text", pairs.map { it.second }.toTypedArray()))
                st.setLong(3, libraryId)
                st.setInt(4, limit)
                st.executeQuery().use { rs ->
                    val rows = buildList { while (rs.next()) add(Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4))) }
                    group(c, rows)
                }
            }
        }
    }

    private class Row(
        val itemId: Long,
        val image: String,
        val path: String?,
        val itemKind: String,
    )

    private class Info(
        val title: String,
        val year: Int?,
        val creator: String?,
        val ids: Map<String, String>,
    )

    private fun group(
        c: java.sql.Connection,
        rows: List<Row>,
    ): List<ImageCandidate> {
        if (rows.isEmpty()) return emptyList()
        val byItem = rows.groupBy { it.itemId }
        val info = info(c, byItem.keys)
        return byItem.mapNotNull { (id, r) ->
            info[id]?.let {
                ImageCandidate(
                    id,
                    r.first().itemKind,
                    it.title,
                    it.year,
                    it.creator,
                    it.ids,
                    r.associate { row ->
                        row.image to
                            row.path
                    },
                )
            }
        }
    }

    private fun info(
        c: java.sql.Connection,
        ids: Collection<Long>,
    ): Map<Long, Info> =
        c.prepareStatement(INFO).use { st ->
            st.setArray(1, c.createArrayOf("bigint", ids.toTypedArray()))
            st.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        val external =
                            rs
                                .getString(5)
                                ?.lineSequence()
                                ?.mapNotNull { l -> l.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }
                                ?.toMap()
                                .orEmpty()
                        put(rs.getLong(1), Info(rs.getString(2), rs.getInt(3).takeUnless { rs.wasNull() }, rs.getString(4), external))
                    }
                }
            }
        }

    /** A search result; [path] null = nothing found. */
    fun save(
        itemId: Long,
        kind: String,
        provider: String,
        path: String?,
    ) {
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO item_remote_image (item_id, kind, provider, path) VALUES (?, ?, ?, ?) " +
                        "ON CONFLICT (item_id, kind) DO UPDATE SET provider = EXCLUDED.provider, path = EXCLUDED.path, looked_at = now()",
                ).use { st ->
                    st.setLong(1, itemId)
                    st.setString(2, kind)
                    st.setString(3, provider)
                    st.setString(4, path)
                    st.executeUpdate()
                }
        }
    }

    private companion object {
        const val CANDIDATES =
            """
            SELECT i.id, w.img, im.path, i.kind
            FROM item i JOIN unnest(?::text[], ?::text[]) AS w(item_kind, img) ON w.item_kind = i.kind
            LEFT JOIN item_image im ON im.item_id = i.id AND (im.kind = w.img OR (w.img = 'fanart' AND im.kind = 'landscape'))
            WHERE i.library_id = ? AND (im.path IS NULL OR im.path LIKE 'embedded:%')
              AND NOT EXISTS (SELECT 1 FROM item_remote_image r WHERE r.item_id = i.id AND r.kind = w.img
                              AND (r.path IS NOT NULL OR r.looked_at > now() - interval '30 days'))
            ORDER BY i.id LIMIT ?
            """
        const val INFO =
            "SELECT i.id, i.title, i.year, " +
                "(SELECT p.name FROM item_person p WHERE p.item_id IN (i.id, i.parent_id) AND p.kind IN ('artist', 'author') " +
                "ORDER BY p.item_id = i.id DESC, p.ord LIMIT 1), " +
                IDS + " FROM item i WHERE i.id = ANY (?)"
    }

    /** Forgets the item's add-on images (new ones are downloaded after a manual assignment). */
    fun forgetItem(itemId: Long) {
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM item_remote_image WHERE item_id = ?").use { st ->
                st.setLong(1, itemId)
                st.executeUpdate()
            }
        }
    }

    /** Forgets the add-on's failed searches (they are retried after a settings change or enabling). */
    fun forgetMisses(provider: String) {
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM item_remote_image WHERE provider = ? AND path IS NULL").use { st ->
                st.setString(1, provider)
                st.executeUpdate()
            }
        }
    }

    /** A downloaded item image: (library, path). */
    fun path(
        itemId: Long,
        kind: String,
    ): Pair<Long, String>? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT i.library_id, r.path FROM item_remote_image r JOIN item i ON i.id = r.item_id " +
                        "WHERE r.item_id = ? AND r.kind = ? AND r.path IS NOT NULL",
                ).use { st ->
                    st.setLong(1, itemId)
                    st.setString(2, kind)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) to rs.getString(2) else null }
                }
        }
}
