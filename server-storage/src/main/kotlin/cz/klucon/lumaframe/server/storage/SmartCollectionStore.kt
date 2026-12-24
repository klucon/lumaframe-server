/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Timestamp
import java.sql.Types
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource

/**
 * A smart collection filter; null = no limit. [maxMinutes] compares the file duration (series without a duration
 * do not match), [unwatched] = an unwatched title, for a series at least one unwatched episode.
 */
data class SmartFilter(
    val libraryId: Long? = null,
    val kinds: Set<String>? = null,
    val genres: Set<String>? = null,
    val yearFrom: Int? = null,
    val yearTo: Int? = null,
    val unwatched: Boolean = false,
    val maxMinutes: Int? = null,
    val addedDays: Int? = null,
    /** title | added | year */
    val sort: String = "title",
) {
    fun toJson(): String =
        buildJsonObject {
            libraryId?.let { put("libraryId", it) }
            kinds?.let { put("kinds", JsonArray(it.map(::JsonPrimitive))) }
            genres?.let { put("genres", JsonArray(it.map(::JsonPrimitive))) }
            yearFrom?.let { put("yearFrom", it) }
            yearTo?.let { put("yearTo", it) }
            put("unwatched", unwatched)
            maxMinutes?.let { put("maxMinutes", it) }
            addedDays?.let { put("addedDays", it) }
            put("sort", sort)
        }.toString()

    companion object {
        fun fromJson(text: String): SmartFilter =
            runCatching {
                val o = Json.parseToJsonElement(text).jsonObject
                SmartFilter(
                    o.long("libraryId"),
                    o.strings("kinds"),
                    o.strings("genres"),
                    o.int("yearFrom"),
                    o.int("yearTo"),
                    o["unwatched"]?.jsonPrimitive?.booleanOrNull ?: false,
                    o.int("maxMinutes"),
                    o.int("addedDays"),
                    o["sort"]?.jsonPrimitive?.contentOrNull ?: "title",
                )
            }.getOrDefault(SmartFilter())

        private fun JsonObject.long(key: String) = this[key]?.jsonPrimitive?.longOrNull

        private fun JsonObject.int(key: String) = this[key]?.jsonPrimitive?.intOrNull

        private fun JsonObject.strings(key: String) = this[key]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet()
    }
}

data class SmartCollection(
    val id: Long,
    val name: String,
    val filter: SmartFilter,
    val pinned: Boolean,
)

/** Smart collections: stored filters of the account and profile and their evaluation over the catalog. */
class SmartCollectionStore(
    private val dataSource: DataSource,
) {
    fun list(
        userId: Long,
        profileId: Long?,
    ): List<SmartCollection> =
        dataSource.connection.use { c ->
            c.prepareStatement(LIST_SQL).use { st ->
                owner(st, 1, userId, profileId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                SmartCollection(
                                    rs.getLong(1),
                                    rs.getString(2),
                                    SmartFilter.fromJson(rs.getString(THIRD)),
                                    rs.getBoolean(FOURTH),
                                ),
                            )
                        }
                    }
                }
            }
        }

    fun get(
        id: Long,
        userId: Long,
        profileId: Long?,
    ): SmartCollection? = list(userId, profileId).firstOrNull { it.id == id }

    fun create(
        userId: Long,
        profileId: Long?,
        name: String,
        filter: SmartFilter,
        pinned: Boolean,
    ): Long =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO smart_collection (user_id, profile_id, name, filter, pinned) VALUES (?, ?, ?, ?::jsonb, ?) RETURNING id",
                ).use { st ->
                    st.setLong(1, userId)
                    st.setObject(2, profileId, Types.BIGINT)
                    st.setString(THIRD, name)
                    st.setString(FOURTH, filter.toJson())
                    st.setBoolean(FIFTH, pinned)
                    st.executeQuery().use { rs -> rs.next().let { rs.getLong(1) } }
                }
        }

    /** An edit; null = unchanged. False = the collection does not exist (or belongs to another profile). */
    fun update(
        id: Long,
        userId: Long,
        profileId: Long?,
        name: String?,
        filter: SmartFilter?,
        pinned: Boolean?,
    ): Boolean =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "UPDATE smart_collection SET name = COALESCE(?, name), filter = COALESCE(?::jsonb, filter), " +
                        "pinned = COALESCE(?, pinned) WHERE id = ? AND $OWNER",
                ).use { st ->
                    st.setString(1, name)
                    st.setString(2, filter?.toJson())
                    st.setObject(THIRD, pinned, Types.BOOLEAN)
                    st.setLong(FOURTH, id)
                    owner(st, FIFTH, userId, profileId)
                    st.executeUpdate() > 0
                }
        }

    fun delete(
        id: Long,
        userId: Long,
        profileId: Long?,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM smart_collection WHERE id = ? AND $OWNER").use { st ->
                st.setLong(1, id)
                owner(st, 2, userId, profileId)
                st.executeUpdate() > 0
            }
        }

    /** Collection items from the libraries [libraryIds] (visible to the profile); watch state by account and profile. */
    fun items(
        filter: SmartFilter,
        libraryIds: Collection<Long>,
        userId: Long,
        profileId: Long?,
        limit: Int,
        offset: Int = 0,
    ): List<ItemSummary> {
        val libraries = filter.libraryId?.let { id -> libraryIds.filter { it == id } } ?: libraryIds
        if (libraries.isEmpty()) return emptyList()
        return dataSource.connection.use { c -> SmartQuery(filter, libraries, userId, profileId).run(c, limit, offset) }
    }

    private fun owner(
        st: PreparedStatement,
        from: Int,
        userId: Long,
        profileId: Long?,
    ) {
        st.setLong(from, userId)
        st.setLong(from + 1, profileId ?: 0)
    }

    private companion object {
        const val OWNER = "user_id = ? AND COALESCE(profile_id, 0) = ?"
        const val LIST_SQL = "SELECT id, name, filter::text, pinned FROM smart_collection WHERE $OWNER ORDER BY lower(name), id"
        const val THIRD = 3
        const val FOURTH = 4
        const val FIFTH = 5
    }
}

/** The smart collection query: filters on the item in the inner query, year and duration on the computed columns. */
private class SmartQuery(
    val filter: SmartFilter,
    val libraries: Collection<Long>,
    val userId: Long,
    val profileId: Long?,
) {
    private val genres = filter.genres.orEmpty().filter { it.isNotBlank() }
    private val kinds = filter.kinds?.filter { it in TOP_KINDS }?.takeIf { it.isNotEmpty() }

    private val inner =
        listOfNotNull(
            "i.library_id = ANY (?) AND i.parent_id IS NULL",
            kinds?.let { "i.kind = ANY (?)" },
            genres.takeIf { it.isNotEmpty() }?.let { g -> g.joinToString(" OR ", "(", ")") { GENRE_MATCH } },
            filter.addedDays?.let { "i.added_at >= ?" },
            if (filter.unwatched) UNWATCHED else null,
        ).joinToString(" AND ")
    private val outer =
        listOfNotNull(
            "TRUE",
            filter.yearFrom?.let { "x.year >= ?" },
            filter.yearTo?.let { "x.year <= ?" },
            filter.maxMinutes?.let { "x.file_duration_ms <= ?" },
        ).joinToString(" AND ")
    private val order =
        when (filter.sort) {
            "added" -> "x.added_at DESC, x.id DESC"
            "year" -> "x.year DESC NULLS LAST, x.sort_title COLLATE ${SortCollation.sql}, x.id"
            else -> "x.sort_title COLLATE ${SortCollation.sql}, x.id"
        }

    fun run(
        c: Connection,
        limit: Int,
        offset: Int,
    ): List<ItemSummary> {
        val sql = "SELECT * FROM ($ITEM_SUMMARY_SQL WHERE $inner) x WHERE $outer ORDER BY $order LIMIT ? OFFSET ?"
        return c.prepareStatement(sql).use { st ->
            var i = bindInner(c, st)
            filter.yearFrom?.let { st.setInt(i++, it) }
            filter.yearTo?.let { st.setInt(i++, it) }
            filter.maxMinutes?.let { st.setLong(i++, it * MINUTE_MS) }
            st.setInt(i++, limit)
            st.setInt(i, offset)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSummary()) } }
        }
    }

    private fun bindInner(
        c: Connection,
        st: PreparedStatement,
    ): Int {
        var i = 1
        st.setArray(i++, c.createArrayOf("bigint", libraries.toTypedArray()))
        kinds?.let { st.setArray(i++, c.createArrayOf("text", it.toTypedArray())) }
        genres.forEach { g -> repeat(GENRE_MATCH_PARAMS) { _ -> st.setString(i++, g) } }
        filter.addedDays?.let { st.setTimestamp(i++, Timestamp.from(Instant.now().minus(Duration.ofDays(it.toLong())))) }
        if (filter.unwatched) {
            repeat(2) { _ ->
                st.setLong(i++, userId)
                st.setLong(i++, profileId ?: 0)
            }
        }
        return i
    }

    companion object {
        val TOP_KINDS = setOf("movie", "series", "video", "audiobook", "artist", "album", "book", "photo")
        const val MINUTE_MS = 60_000L
        const val GENRE_MATCH_PARAMS = 3
        val GENRE_MATCH = GENRE_FILTER_SQL
        const val PLAYED =
            "EXISTS (SELECT 1 FROM user_item_data d WHERE d.item_id = %s AND d.user_id = ? AND COALESCE(d.profile_id, 0) = ? AND d.played)"
        val UNWATCHED =
            "(CASE WHEN i.kind = 'series' THEN EXISTS (SELECT 1 FROM item s JOIN item e ON e.parent_id = s.id " +
                "WHERE s.parent_id = i.id AND NOT ${PLAYED.format("e.id")}) ELSE NOT ${PLAYED.format("i.id")} END)"
    }
}
