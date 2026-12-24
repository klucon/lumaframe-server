/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.text.Normalizer
import javax.sql.DataSource

/** A person in search results: title count and photo (item, kind, order – for the photo URL). */
data class PersonHit(
    val name: String,
    val count: Int,
    val photo: Triple<Long, String, Int>?,
    /** The central person – a link to the person page and their photo; null = only a name from the NFO. */
    val personId: Long? = null,
    val personPhoto: Boolean = false,
)

data class SearchResult(
    val items: List<ItemSummary>,
    val people: List<PersonHit>,
)

/**
 * Search across libraries: titles of movies, series and videos (including the original title) and people's names.
 * Case- and diacritics-insensitive ("cert" finds "Čert"); matches from the start of the title first.
 */
class SearchQueries(
    private val dataSource: DataSource,
) {
    fun search(
        libraries: Collection<Long>,
        query: String,
        limit: Int,
    ): SearchResult {
        val pattern = "%" + escape(fold(query)) + "%"
        val prefix = escape(fold(query)) + "%"
        return dataSource.connection.use { c ->
            val ids =
                c
                    .prepareStatement(
                        "SELECT i.id FROM item i WHERE i.library_id = ANY (?) AND i.kind IN ($KINDS) " +
                            "AND (${sqlFold("i.title")} LIKE ? OR ${sqlFold("COALESCE(i.original_title, '')")} LIKE ?) " +
                            "ORDER BY ${sqlFold("i.title")} LIKE ? DESC, i.sort_title COLLATE ${SortCollation.sql}, i.id LIMIT ?",
                    ).use { st ->
                        st.setArray(1, c.createArrayOf("bigint", libraries.toTypedArray()))
                        st.setString(2, pattern)
                        st.setString(3, pattern)
                        st.setString(4, prefix)
                        st.setInt(5, limit)
                        st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
                    }
            val people =
                c
                    .prepareStatement(
                        "SELECT p.name, count(DISTINCT p.item_id)::int AS n, " +
                            "(array_agg(p.item_id ORDER BY p.image_path IS NULL, p.item_id))[1] AS photo_item, " +
                            "(array_agg(p.kind ORDER BY p.image_path IS NULL, p.item_id))[1] AS photo_kind, " +
                            "(array_agg(p.ord ORDER BY p.image_path IS NULL, p.item_id))[1] AS photo_ord, " +
                            "bool_or(p.image_path IS NOT NULL) AS has_photo " +
                            "FROM item_person p JOIN item i ON i.id = p.item_id WHERE i.library_id = ANY (?) " +
                            "AND ${sqlFold("p.name")} LIKE ? GROUP BY p.name " +
                            "ORDER BY ${sqlFold("p.name")} LIKE ? DESC, n DESC, p.name LIMIT ?",
                    ).use { st ->
                        st.setArray(1, c.createArrayOf("bigint", libraries.toTypedArray()))
                        st.setString(2, pattern)
                        st.setString(3, prefix)
                        st.setInt(4, PEOPLE_LIMIT)
                        st.executeQuery().use { rs ->
                            buildList {
                                while (rs.next()) {
                                    val photo =
                                        if (rs.getBoolean("has_photo")) {
                                            Triple(rs.getLong("photo_item"), rs.getString("photo_kind"), rs.getInt("photo_ord"))
                                        } else {
                                            null
                                        }
                                    add(PersonHit(rs.getString("name"), rs.getInt("n"), photo))
                                }
                            }
                        }
                    }
            // Central people (with an ID, photo and person page) win; a name only from the NFO stays when
            // there is no central person of the same name.
            val central = centralPeople(c, libraries, pattern, prefix)
            val names = central.map { fold(it.name) }.toSet()
            SearchResult(QueueQueries.ordered(c, ids), (central + people.filter { fold(it.name) !in names }).take(PEOPLE_LIMIT))
        }
    }

    /** Central people from add-ons with credits in accessible libraries; title count (episodes under the series). */
    private fun centralPeople(
        c: java.sql.Connection,
        libraries: Collection<Long>,
        pattern: String,
        prefix: String,
    ): List<PersonHit> =
        c.prepareStatement(CENTRAL).use { st ->
            st.setArray(1, c.createArrayOf("bigint", libraries.toTypedArray()))
            st.setString(2, pattern)
            st.setString(3, prefix)
            st.setInt(4, PEOPLE_LIMIT)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(PersonHit(rs.getString(2), rs.getInt(3), null, rs.getLong(1), rs.getBoolean(4)))
                }
            }
        }

    /** Titles with the person [name] (exact name match), from the newest. */
    fun byPerson(
        libraries: Collection<Long>,
        name: String,
        limit: Int,
    ): List<ItemSummary> =
        dataSource.connection.use { c ->
            val ids =
                c
                    .prepareStatement(
                        "SELECT i.id FROM item i WHERE i.library_id = ANY (?) AND i.kind IN ($KINDS) " +
                            "AND EXISTS (SELECT 1 FROM item_person p WHERE p.item_id = i.id AND p.name = ?) " +
                            "ORDER BY i.year DESC NULLS LAST, i.sort_title COLLATE ${SortCollation.sql}, i.id LIMIT ?",
                    ).use { st ->
                        st.setArray(1, c.createArrayOf("bigint", libraries.toTypedArray()))
                        st.setString(2, name)
                        st.setInt(3, limit)
                        st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
                    }
            QueueQueries.ordered(c, ids)
        }

    companion object {
        /** Item kinds in search results. */
        private const val KINDS = "'movie', 'series', 'video', 'audiobook', 'artist', 'album', 'track', 'book'"

        private const val PEOPLE_LIMIT = 12
        private val CENTRAL =
            "SELECT p.id, p.name, count(DISTINCT CASE WHEN i.kind = 'episode' THEN COALESCE(gp.id, i.id) ELSE i.id END)::int AS n, " +
                "p.photo_path IS NOT NULL FROM person p JOIN item_credit cr ON cr.person_id = p.id JOIN item i ON i.id = cr.item_id " +
                "LEFT JOIN item s ON s.id = i.parent_id LEFT JOIN item gp ON gp.id = s.parent_id " +
                "WHERE i.library_id = ANY (?) AND ${sqlFold("p.name")} LIKE ? GROUP BY p.id " +
                "ORDER BY ${sqlFold("p.name")} LIKE ? DESC, n DESC, p.name LIMIT ?"
        private const val ACCENTED = "áäčďéěëíňóöřšťúůüýžàâèêîôûçñľĺŕ"
        private const val PLAIN = "aacdeeeinoorstuuuyzaaeeioucnllr"

        /** SQL expression: lower case without diacritics (the unaccent extension is not in the database). */
        private fun sqlFold(column: String) = "translate(lower($column), '$ACCENTED', '$PLAIN')"

        /** The search text the same way: lower case without diacritics. */
        fun fold(text: String): String =
            Normalizer
                .normalize(text.trim().lowercase(), Normalizer.Form.NFD)
                .replace(Regex("\\p{Mn}+"), "")

        private fun escape(text: String) = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    }
}
