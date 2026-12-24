/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Timestamp
import java.time.Instant
import javax.sql.DataSource

/** A file waiting for technical analysis. */
data class FileToProbe(
    val id: Long,
    val path: String,
    val size: Long,
    val modified: Instant,
)

/** Results of the technical analysis of files. */
class ProbeStore(
    private val dataSource: DataSource,
) {
    /** Files without analysis or changed since the last analysis (size, modification time). */
    fun pending(limit: Int): List<FileToProbe> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT id, path, size_bytes, modified_at FROM media_file " +
                        "WHERE (probed_size IS NULL OR probed_size <> size_bytes OR probed_modified <> modified_at) " +
                        // ffprobe does not read e-books and photos
                        "AND NOT EXISTS (SELECT 1 FROM item i WHERE i.id = media_file.item_id AND i.kind IN ('book', 'photo')) " +
                        "ORDER BY id LIMIT ?",
                ).use { st ->
                    st.setInt(1, limit)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    FileToProbe(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getTimestamp(4).toInstant()),
                                )
                            }
                        }
                    }
                }
        }

    /** Stores the result ([json]) or an analysis error; size and modification time decide when to analyse again. */
    fun save(
        file: FileToProbe,
        json: String?,
        error: String?,
    ) {
        // The analysis result and the track tags at once.
        dataSource.inTransaction { c ->
            c
                .prepareStatement(
                    "UPDATE media_file SET media_info = ?::jsonb, probe_error = ?, probed_size = ?, probed_modified = ? WHERE id = ?",
                ).use { st ->
                    st.setString(1, json)
                    st.setString(2, error?.take(MAX_ERROR))
                    st.setLong(3, file.size)
                    st.setTimestamp(4, Timestamp.from(file.modified))
                    st.setLong(5, file.id)
                    st.executeUpdate()
                }
            if (json != null) applyTrackTags(c, file.id)
        }
    }

    /** A track: title, number and disc from the file tags; a locked title stays. */
    private fun applyTrackTags(
        c: java.sql.Connection,
        fileId: Long,
    ) {
        c
            .prepareStatement(
                """
                UPDATE item i SET title = t.title, sort_title = t.title,
                    episode_number = COALESCE(t.track, i.episode_number), season_number = COALESCE(t.disc, i.season_number),
                    metadata_from = 'tag', updated_at = now()
                FROM (SELECT f.item_id, NULLIF(btrim(f.media_info -> 'tags' ->> 'title'), '') AS title,
                             substring(f.media_info -> 'tags' ->> 'track' FROM '^\s*(\d{1,4})')::int AS track,
                             substring(f.media_info -> 'tags' ->> 'disc' FROM '^\s*(\d{1,3})')::int AS disc
                      FROM media_file f WHERE f.id = ?) t
                WHERE i.id = t.item_id AND i.kind = 'track' AND t.title IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM item_field lf WHERE lf.item_id = i.id AND lf.field = 'title' AND lf.locked)
                """.trimIndent(),
            ).use { st ->
                st.setLong(1, fileId)
                st.executeUpdate()
            }
    }

    private companion object {
        const val MAX_ERROR = 1000
    }
}
