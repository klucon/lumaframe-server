/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import javax.sql.DataSource

/** A track for lyrics search: file, library and data for the provider. */
data class LyricsTrack(
    val fileId: Long,
    val libraryId: Long,
    val path: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val durationMs: Long?,
)

/** Stored lyrics from an add-on; [source] null = not found. */
data class StoredLyrics(
    val source: String?,
    val synced: Boolean,
    val content: String?,
    val url: String?,
    val fresh: Boolean,
)

/** Song lyrics from add-ons and track data for searching them. */
class LyricsStore(
    private val dataSource: DataSource,
) {
    /** A track by file; null = the file does not exist or does not belong to a track. */
    fun track(fileId: Long): LyricsTrack? =
        dataSource.connection.use { c ->
            c.prepareStatement(TRACK).use { st ->
                st.setLong(1, fileId)
                st.executeQuery().use { rs ->
                    if (!rs.next()) {
                        null
                    } else {
                        LyricsTrack(
                            fileId,
                            rs.getLong("library_id"),
                            rs.getString("path"),
                            rs.getString("title"),
                            rs.getString("artist"),
                            rs.getString("album"),
                            rs.getLong("duration_ms").takeUnless { rs.wasNull() },
                        )
                    }
                }
            }
        }

    fun cached(fileId: Long): StoredLyrics? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT source, synced, content, url, fetched_at > now() - interval '30 days' FROM track_lyrics WHERE file_id = ?",
                ).use { st ->
                    st.setLong(1, fileId)
                    st.executeQuery().use { rs ->
                        if (rs.next()) {
                            StoredLyrics(
                                rs.getString(1),
                                rs.getBoolean(2),
                                rs.getString(3),
                                rs.getString(4),
                                rs.getBoolean(5),
                            )
                        } else {
                            null
                        }
                    }
                }
        }

    fun save(
        fileId: Long,
        lyrics: StoredLyrics,
    ) {
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO track_lyrics (file_id, source, synced, content, url, fetched_at) VALUES (?, ?, ?, ?, ?, now()) " +
                        "ON CONFLICT (file_id) DO UPDATE SET source = EXCLUDED.source, synced = EXCLUDED.synced, " +
                        "content = EXCLUDED.content, url = EXCLUDED.url, fetched_at = now()",
                ).use { st ->
                    st.setLong(1, fileId)
                    st.setString(2, lyrics.source)
                    st.setBoolean(3, lyrics.synced)
                    st.setString(4, lyrics.content)
                    st.setString(5, lyrics.url)
                    st.executeUpdate()
                }
        }
    }

    private companion object {
        val TRACK =
            """
            SELECT i.library_id, f.path, i.title,
              COALESCE(
                (SELECT p.name FROM item_person p WHERE p.item_id IN (i.id, i.parent_id) AND p.kind = 'artist'
                 ORDER BY p.item_id = i.id DESC, p.ord LIMIT 1),
                (SELECT g.title FROM item a JOIN item g ON g.id = a.parent_id WHERE a.id = i.parent_id AND g.kind = 'artist')
              ) AS artist,
              (SELECT a.title FROM item a WHERE a.id = i.parent_id AND a.kind = 'album') AS album,
              (f.media_info::jsonb->>'durationMs')::bigint AS duration_ms
            FROM media_file f JOIN item i ON i.id = f.item_id
            WHERE f.id = ? AND i.kind = 'track'
            """.trimIndent()
    }
}
