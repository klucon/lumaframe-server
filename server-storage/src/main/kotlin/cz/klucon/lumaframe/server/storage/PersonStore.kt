/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import java.sql.Date
import java.time.LocalDate
import javax.sql.DataSource

/** A person's credit on a title from the provider (TMDB). */
data class CreditRow(
    val providerId: String,
    val name: String,
    /** actor | guest | crew */
    val kind: String,
    val character: String? = null,
    val department: String? = null,
    val job: String? = null,
    val profileUrl: String? = null,
)

/** Person details from the provider. */
data class PersonDetails(
    val name: String,
    val birthday: LocalDate?,
    val deathday: LocalDate?,
    val birthplace: String?,
    val biography: String?,
    val knownFor: String?,
    val gender: Int?,
    val profileUrl: String?,
    /** The biography language (may be the English fallback). */
    val biographyLanguage: String? = null,
    /** tmdb | wikipedia */
    val biographySource: String? = null,
    /** A link to the biography source (Wikipedia – the CC BY-SA licence requires attribution). */
    val biographyUrl: String? = null,
    /** The person's Wikidata ID from the provider – for enrichment add-ons; not stored. */
    val wikidataId: String? = null,
)

/** A title from the person's complete filmography at the provider (also outside the library). */
data class FilmographyEntry(
    /** movie | tv */
    val mediaType: String,
    val providerId: String,
    val title: String,
    val year: Int?,
    /** cast | crew */
    val kind: String,
    val character: String?,
    val job: String?,
    val episodes: Int?,
)

/** A person in the server database. */
data class StoredPersonRecord(
    val id: Long,
    val provider: String,
    val providerId: String,
    val name: String,
    val photoPath: String?,
    val birthday: LocalDate?,
    val deathday: LocalDate?,
    val birthplace: String?,
    val biography: String?,
    val knownFor: String?,
    val gender: Int?,
    /** The language the details were loaded in (metadata language). */
    val language: String? = null,
    val biographyLanguage: String? = null,
    val biographySource: String? = null,
    val biographyUrl: String? = null,
)

/** A person missing details or a photo (or with a biography in another language). */
data class PersonCandidate(
    val id: Long,
    val provider: String,
    val providerId: String,
    val name: String,
)

/** A person's credit on a library title (for the person page). */
data class PersonCredit(
    /** a movie or series (the series for episodes) */
    val titleId: Long,
    val kind: String,
    val character: String?,
    val job: String?,
    /** how many episodes the credit comes from (0 = the title itself) */
    val episodes: Int,
)

/**
 * Central people: one person per provider ID, one photo and one biography. Titles refer to it
 * through `item_credit`.
 */
class PersonStore(
    private val dataSource: DataSource,
) {
    /** Replaces the cast and crew of the item [itemId] from the provider [provider]. */
    fun saveCredits(
        itemId: Long,
        provider: String,
        credits: List<CreditRow>,
    ) {
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                val ids = upsertPeople(c, provider, credits)
                c.prepareStatement("DELETE FROM item_credit WHERE item_id = ?").use { st ->
                    st.setLong(1, itemId)
                    st.executeUpdate()
                }
                insertCredits(c, itemId, credits, ids)
                c.commit()
            } catch (e: java.sql.SQLException) {
                c.rollback()
                throw e
            }
        }
    }

    private fun upsertPeople(
        c: Connection,
        provider: String,
        credits: List<CreditRow>,
    ): Map<String, Long> {
        val people = credits.distinctBy { it.providerId }
        if (people.isEmpty()) return emptyMap()
        return c
            .prepareStatement(
                "INSERT INTO person (provider, provider_id, name, profile_url) " +
                    "SELECT ?, u.pid, u.name, u.url FROM unnest(?::text[], ?::text[], ?::text[]) AS u(pid, name, url) " +
                    "ON CONFLICT (provider, provider_id) DO UPDATE SET name = EXCLUDED.name, " +
                    "profile_url = COALESCE(EXCLUDED.profile_url, person.profile_url) RETURNING provider_id, id",
            ).use { st ->
                st.setString(1, provider)
                st.setArray(2, c.createArrayOf("text", people.map { it.providerId }.toTypedArray()))
                st.setArray(3, c.createArrayOf("text", people.map { it.name }.toTypedArray()))
                st.setArray(4, c.createArrayOf("text", people.map { it.profileUrl }.toTypedArray()))
                st.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getLong(2)) } }
            }
    }

    private fun insertCredits(
        c: Connection,
        itemId: Long,
        credits: List<CreditRow>,
        ids: Map<String, Long>,
    ) {
        if (credits.isEmpty()) return
        val ordered = credits.groupBy { it.kind }.flatMap { (_, list) -> list.mapIndexed { i, r -> i to r } }
        c
            .prepareStatement(
                "INSERT INTO item_credit (item_id, person_id, kind, ord, character, department, job) " +
                    "SELECT ?, u.pid, u.kind, u.ord, u.ch, u.dep, u.job " +
                    "FROM unnest(?::bigint[], ?::text[], ?::int[], ?::text[], ?::text[], ?::text[]) AS u(pid, kind, ord, ch, dep, job)",
            ).use { st ->
                st.setLong(1, itemId)
                st.setArray(2, c.createArrayOf("bigint", ordered.map { ids.getValue(it.second.providerId) }.toTypedArray()))
                st.setArray(3, c.createArrayOf("text", ordered.map { it.second.kind }.toTypedArray()))
                st.setArray(4, c.createArrayOf("integer", ordered.map { it.first }.toTypedArray()))
                st.setArray(5, c.createArrayOf("text", ordered.map { it.second.character }.toTypedArray()))
                st.setArray(6, c.createArrayOf("text", ordered.map { it.second.department }.toTypedArray()))
                st.setArray(7, c.createArrayOf("text", ordered.map { it.second.job }.toTypedArray()))
                st.executeUpdate()
            }
    }

    /** People without details, or with a biography in a language other than [language]. */
    fun candidates(
        language: String,
        limit: Int,
    ): List<PersonCandidate> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT id, provider, provider_id, name FROM person WHERE language IS DISTINCT FROM ? ORDER BY id LIMIT ?",
                ).use { st ->
                    st.setString(1, language)
                    st.setInt(2, limit)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    PersonCandidate(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                                )
                            }
                        }
                    }
                }
        }

    /** Stores details; [details] null = the provider does not know the person (not tried again). */
    fun saveDetails(
        id: Long,
        details: PersonDetails?,
        photoPath: String?,
        language: String,
    ) {
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "UPDATE person SET birthday = ?, deathday = ?, birthplace = ?, biography = ?, known_for = ?, gender = ?, " +
                        "profile_url = COALESCE(?, profile_url), photo_path = COALESCE(?, photo_path), language = ?, " +
                        "bio_language = ?, bio_source = ?, bio_url = ?, details_at = now() WHERE id = ?",
                ).use { st ->
                    var i = 0
                    st.setDate(++i, details?.birthday?.let(Date::valueOf))
                    st.setDate(++i, details?.deathday?.let(Date::valueOf))
                    st.setObject(++i, details?.birthplace)
                    st.setObject(++i, details?.biography)
                    st.setObject(++i, details?.knownFor)
                    st.setObject(++i, details?.gender, java.sql.Types.SMALLINT)
                    st.setObject(++i, details?.profileUrl)
                    st.setObject(++i, photoPath)
                    st.setObject(++i, language)
                    st.setObject(++i, details?.biographyLanguage)
                    st.setObject(++i, details?.biographySource)
                    st.setObject(++i, details?.biographyUrl)
                    st.setLong(++i, id)
                    st.executeUpdate()
                }
        }
    }

    fun person(id: Long): StoredPersonRecord? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT id, provider, provider_id, name, photo_path, birthday, deathday, birthplace, biography, known_for, gender, " +
                        "language, bio_language, bio_source, bio_url " +
                        "FROM person WHERE id = ?",
                ).use { st ->
                    st.setLong(1, id)
                    st.executeQuery().use { rs ->
                        if (!rs.next()) return null
                        StoredPersonRecord(
                            rs.getLong("id"),
                            rs.getString("provider"),
                            rs.getString("provider_id"),
                            rs.getString("name"),
                            rs.getString("photo_path"),
                            rs.getDate("birthday")?.toLocalDate(),
                            rs.getDate("deathday")?.toLocalDate(),
                            rs.getString("birthplace"),
                            rs.getString("biography"),
                            rs.getString("known_for"),
                            rs.getInt("gender").takeUnless { rs.wasNull() },
                            rs.getString("language"),
                            rs.getString("bio_language"),
                            rs.getString("bio_source"),
                            rs.getString("bio_url"),
                        )
                    }
                }
        }

    /** The person's credits on titles from the libraries [libraryIds]; episodes are summed under their series. */
    fun credits(
        personId: Long,
        libraryIds: Collection<Long>,
    ): List<PersonCredit> =
        dataSource.connection.use { c ->
            c.prepareStatement(CREDITS).use { st ->
                st.setLong(1, personId)
                st.setArray(2, c.createArrayOf("bigint", libraryIds.toTypedArray()))
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) add(PersonCredit(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5)))
                    }
                }
            }
        }

    /** Path to the person's photo in the server cache. */
    fun photoPath(personId: Long): String? =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT photo_path FROM person WHERE id = ?").use { st ->
                st.setLong(1, personId)
                st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    /** Libraries in which the person has some credit. */
    fun libraries(personId: Long): Set<Long> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT DISTINCT i.library_id FROM item_credit cr JOIN item i ON i.id = cr.item_id WHERE cr.person_id = ?",
                ).use { st ->
                    st.setLong(1, personId)
                    st.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getLong(1)) } }
                }
        }

    /** Title summaries (movie, series) for the person page. */
    fun titles(ids: Collection<Long>): List<ItemSummary> =
        if (ids.isEmpty()) {
            emptyList()
        } else {
            dataSource.connection.use { c ->
                c.prepareStatement("$ITEM_SUMMARY_SQL WHERE i.id = ANY (?)").use { st ->
                    st.setArray(1, c.createArrayOf("bigint", ids.toTypedArray()))
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSummary()) } }
                }
            }
        }

    private companion object {
        const val CREDITS =
            """
            SELECT CASE WHEN i.kind = 'episode' THEN COALESCE(gp.id, p.id, i.id) ELSE i.id END AS title_id,
                   cr.kind, cr.character, cr.job, count(*) FILTER (WHERE i.kind = 'episode')::int
            FROM item_credit cr JOIN item i ON i.id = cr.item_id
            LEFT JOIN item p ON p.id = i.parent_id LEFT JOIN item gp ON gp.id = p.parent_id
            WHERE cr.person_id = ? AND i.library_id = ANY (?)
            GROUP BY 1, cr.kind, cr.character, cr.job
            """
    }
}
