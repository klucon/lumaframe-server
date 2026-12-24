/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import javax.sql.DataSource

/** A video file and what the subtitle search needs about it: a movie, or an episode with the series ID. */
data class SubtitleTarget(
    val fileId: Long,
    val libraryId: Long,
    val path: String,
    val size: Long,
    /** movie | episode | video */
    val kind: String,
    /** The movie title, for an episode the series title. */
    val title: String,
    val year: Int?,
    /** The movie ID, for an episode the series ID. */
    val ids: Map<String, String>,
    val season: Int?,
    val episode: Int?,
)

data class SubtitleDownload(
    val id: Long,
    val fileId: Long?,
    val libraryId: Long,
    val path: String,
    val language: String,
    val provider: String,
    val sizeBytes: Long,
    val createdAt: Instant,
)

/** Subtitles downloaded from add-ons. */
class SubtitleStore(
    private val dataSource: DataSource,
) {
    fun target(fileId: Long): SubtitleTarget? =
        dataSource.connection.use { c ->
            c.prepareStatement(TARGET).use { st ->
                st.setLong(1, fileId)
                st.executeQuery().use { rs ->
                    if (!rs.next()) return null
                    val ids =
                        rs.getString("ids")?.let { text ->
                            (Json.parseToJsonElement(text) as? JsonObject)
                                ?.mapNotNull { (k, v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }
                                ?.toMap()
                        }
                    SubtitleTarget(
                        rs.getLong("file_id"),
                        rs.getLong("library_id"),
                        rs.getString("path"),
                        rs.getLong("size_bytes"),
                        rs.getString("kind"),
                        rs.getString("title"),
                        rs.getInt("year").takeUnless { rs.wasNull() },
                        ids.orEmpty(),
                        rs.getInt("season_number").takeUnless { rs.wasNull() },
                        rs.getInt("episode_number").takeUnless { rs.wasNull() },
                    )
                }
            }
        }

    fun record(
        d: SubtitleDownload,
        providerRef: String,
    ): Long =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO subtitle_download (file_id, library_id, path, language, provider, provider_ref, size_bytes) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id",
                ).use { st ->
                    st.setObject(1, d.fileId)
                    st.setLong(2, d.libraryId)
                    st.setString(3, d.path)
                    st.setString(4, d.language)
                    st.setString(5, d.provider)
                    st.setString(6, providerRef)
                    st.setLong(7, d.sizeBytes)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0 }
                }
        }

    fun downloads(fileId: Long): List<SubtitleDownload> = select("WHERE file_id = ? ORDER BY id", fileId)

    fun download(id: Long): SubtitleDownload? = select("WHERE id = ?", id).firstOrNull()

    fun delete(id: Long): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM subtitle_download WHERE id = ?").use { st ->
                st.setLong(1, id)
                st.executeUpdate() > 0
            }
        }

    private fun select(
        where: String,
        id: Long,
    ): List<SubtitleDownload> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT id, file_id, library_id, path, language, provider, size_bytes, created_at FROM subtitle_download $where",
                ).use { st ->
                    st.setLong(1, id)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    SubtitleDownload(
                                        rs.getLong(1),
                                        rs.getLong(2).takeUnless { rs.wasNull() },
                                        rs.getLong(C3),
                                        rs.getString(C4),
                                        rs.getString(C5),
                                        rs.getString(C6),
                                        rs.getLong(C7),
                                        rs.getTimestamp(C8).toInstant(),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    private companion object {
        const val C3 = 3
        const val C4 = 4
        const val C5 = 5
        const val C6 = 6
        const val C7 = 7
        const val C8 = 8

        /** For an episode the series title, year and ID (the episode's parent is the series, or a season in the series). */
        const val TARGET =
            "SELECT f.id AS file_id, i.library_id, f.path, f.size_bytes, i.kind, i.season_number, i.episode_number, " +
                "COALESCE(s.title, i.title) AS title, COALESCE(s.year, i.year) AS year, " +
                "(SELECT json_object_agg(e.provider, e.value) FROM external_id e WHERE e.item_id = COALESCE(s.id, i.id)) AS ids " +
                "FROM media_file f JOIN item i ON i.id = f.item_id " +
                "LEFT JOIN item p1 ON p1.id = i.parent_id LEFT JOIN item p2 ON p2.id = p1.parent_id " +
                "LEFT JOIN item s ON i.kind = 'episode' AND s.id = CASE WHEN p1.kind = 'series' THEN p1.id " +
                "WHEN p2.kind = 'series' THEN p2.id END " +
                "WHERE f.id = ?"
    }
}
