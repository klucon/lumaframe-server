/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource

/** A stored filmography: language, load time and titles. */
data class StoredFilmography(
    val language: String,
    val fetchedAt: Instant,
    val entries: List<FilmographyEntry>,
) {
    fun fresh(
        language: String?,
        maxAge: Duration,
    ): Boolean = (language == null || language == this.language) && fetchedAt.isAfter(Instant.now().minus(maxAge))
}

/** People's complete filmography and its links to titles in the library. */
class FilmographyStore(
    private val dataSource: DataSource,
) {
    fun get(personId: Long): StoredFilmography? =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT language, fetched_at, entries::text FROM person_filmography WHERE person_id = ?").use { st ->
                st.setLong(1, personId)
                st.executeQuery().use { rs ->
                    if (rs.next()) StoredFilmography(rs.getString(1), rs.getTimestamp(2).toInstant(), parse(rs.getString(3))) else null
                }
            }
        }

    fun save(
        personId: Long,
        language: String,
        entries: List<FilmographyEntry>,
    ) {
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO person_filmography (person_id, language, entries) VALUES (?, ?, ?::jsonb) " +
                        "ON CONFLICT (person_id) DO UPDATE SET language = EXCLUDED.language, entries = EXCLUDED.entries, " +
                        "fetched_at = now()",
                ).use { st ->
                    st.setLong(1, personId)
                    st.setString(2, language)
                    st.setString(3, JsonArray(entries.map(::json)).toString())
                    st.executeUpdate()
                }
        }
    }

    /**
     * Titles from the libraries [libraryIds] by provider ID: ("movie"|"tv", ID) → item id. Matched through
     * external IDs from the NFO and through add-on metadata.
     */
    fun inLibrary(
        entries: List<FilmographyEntry>,
        libraryIds: Collection<Long>,
        provider: String,
    ): Map<Pair<String, String>, Long> {
        val ids = entries.map { it.providerId }.distinct()
        if (ids.isEmpty() || libraryIds.isEmpty()) return emptyMap()
        return dataSource.connection.use { c ->
            c.prepareStatement(MATCH).use { st ->
                st.setString(1, provider)
                st.setString(2, provider)
                st.setArray(3, c.createArrayOf("bigint", libraryIds.toTypedArray()))
                st.setArray(4, c.createArrayOf("text", ids.toTypedArray()))
                st.setArray(5, c.createArrayOf("text", ids.toTypedArray()))
                st.executeQuery().use { rs ->
                    buildMap {
                        while (rs.next()) putIfAbsent((if (rs.getString(2) == "movie") "movie" else "tv") to rs.getString(3), rs.getLong(1))
                    }
                }
            }
        }
    }

    private fun json(e: FilmographyEntry) =
        JsonObject(
            mapOf(
                "mediaType" to JsonPrimitive(e.mediaType),
                "providerId" to JsonPrimitive(e.providerId),
                "title" to JsonPrimitive(e.title),
                "year" to JsonPrimitive(e.year),
                "kind" to JsonPrimitive(e.kind),
                "character" to JsonPrimitive(e.character),
                "job" to JsonPrimitive(e.job),
                "episodes" to JsonPrimitive(e.episodes),
            ),
        )

    private fun parse(text: String): List<FilmographyEntry> =
        Json.parseToJsonElement(text).jsonArray.map { it.jsonObject }.mapNotNull { o ->
            fun s(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull

            fun i(key: String) = (o[key] as? JsonPrimitive)?.intOrNull
            val type = s("mediaType")
            val id = s("providerId")
            val title = s("title")
            if (type == null || id == null || title == null) {
                null
            } else {
                FilmographyEntry(type, id, title, i("year"), s("kind") ?: "cast", s("character"), s("job"), i("episodes"))
            }
        }

    private companion object {
        const val MATCH =
            """
            SELECT i.id, i.kind, COALESCE(x.value, m.provider_id)
            FROM item i
            LEFT JOIN external_id x ON x.item_id = i.id AND x.provider = ?
            LEFT JOIN item_provider_metadata m ON m.item_id = i.id AND m.provider = ?
            WHERE i.kind IN ('movie', 'series') AND i.library_id = ANY (?) AND (x.value = ANY (?) OR m.provider_id = ANY (?))
            """
    }
}
