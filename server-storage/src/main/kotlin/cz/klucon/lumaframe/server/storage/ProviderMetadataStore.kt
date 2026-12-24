/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import javax.sql.DataSource

/** A movie or series waiting for metadata from an add-on. */
data class MetadataCandidate(
    val itemId: Long,
    val kind: String,
    val title: String,
    val year: Int?,
    /** IDs in databases (tmdb, imdb …) from the NFO. */
    val ids: Map<String, String>,
    /** The album artist – for searching the album at a music provider. */
    val creator: String? = null,
)

/** A series episode and its season and episode at the provider (for a multi-episode file also the last episode of the range). */
data class EpisodeTarget(
    val itemId: Long,
    val season: Int,
    val episode: Int,
    val episodeEnd: Int?,
) {
    val numbers: List<Pair<Int, Int>> get() = (episode..(episodeEnd?.coerceAtLeast(episode) ?: episode)).map { season to it }
}

/** Metadata from the provider for one item: fields as a JSON object (text). */
data class ProviderRecord(
    val provider: String,
    val providerId: String?,
    val language: String,
    val overrideNfo: Boolean,
    val fieldsJson: String,
)

/**
 * Metadata from add-ons in the `item_provider_metadata` table, which the scan does not delete. Series seasons and episodes are
 * stored by season and episode numbers under the series.
 */
class ProviderMetadataStore(
    private val dataSource: DataSource,
) {
    /**
     * Library movies and series without metadata in the language [language], with stale metadata (add-on settings
     * changed) or not found more than 30 days ago.
     */
    fun candidates(
        libraryId: Long,
        language: String,
        limit: Int,
    ): List<MetadataCandidate> =
        dataSource.connection.use { c ->
            c.prepareStatement(CANDIDATES).use { st ->
                st.setLong(1, libraryId)
                st.setString(2, language)
                st.setInt(3, limit)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                MetadataCandidate(
                                    rs.getLong(1),
                                    rs.getString(2),
                                    rs.getString(3),
                                    rs.getInt(4).takeUnless { rs.wasNull() },
                                    ids(rs.getString(5)),
                                    rs.getString(6),
                                ),
                            )
                        }
                    }
                }
            }
        }

    /** Season numbers of the series (for loading episodes). */
    fun seasons(seriesId: Long): List<Int> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT season_number FROM item WHERE parent_id = ? AND kind = 'season' AND season_number IS NOT NULL " +
                        "UNION SELECT em.season FROM episode_mapping em JOIN item e ON e.id = " +
                        "em.item_id JOIN item s ON s.id = e.parent_id " +
                        "WHERE s.parent_id = ? ORDER BY 1",
                ).use { st ->
                    st.setLong(1, seriesId)
                    st.setLong(2, seriesId)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getInt(1)) } }
                }
        }

    fun save(
        itemId: Long,
        record: ProviderRecord,
    ) {
        dataSource.connection.use { c ->
            c.prepareStatement(UPSERT).use { st ->
                st.bind(itemId, record)
                st.executeUpdate()
            }
        }
    }

    /** Fields of items under the series (seasons, episodes): item id → fields as a JSON object. */
    fun saveFields(
        base: ProviderRecord,
        fields: Map<Long, String>,
    ) {
        if (fields.isEmpty()) return
        dataSource.connection.use { c ->
            c.prepareStatement(UPSERT).use { st ->
                for ((itemId, json) in fields) {
                    st.bind(itemId, base.copy(fieldsJson = json))
                    st.addBatch()
                }
                st.executeBatch()
            }
        }
    }

    /** Deletes metadata of episodes the provider has nothing for (for example after a manual assignment change). */
    fun clear(itemIds: Collection<Long>) {
        if (itemIds.isEmpty()) return
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM item_provider_metadata WHERE item_id = ANY (?)").use { st ->
                st.setArray(1, c.createArrayOf("bigint", itemIds.toTypedArray()))
                st.executeUpdate()
            }
        }
    }

    /** Seasons under the series: season number → ids of the season items. */
    fun seasonIds(seriesId: Long): Map<Int, List<Long>> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT season_number, id FROM item WHERE parent_id = ? AND kind = 'season' AND season_number IS NOT NULL",
                ).use { st ->
                    st.setLong(1, seriesId)
                    st.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(rs.getInt(1) to rs.getLong(2)) }.groupBy({ it.first }, { it.second })
                    }
                }
        }

    /**
     * Episodes under the series with the target season and episode at the provider: a manual assignment, otherwise the numbers from the
     * file name (season from the season folder). Several files of the same episode (versions) all get the metadata.
     */
    fun episodeTargets(seriesId: Long): List<EpisodeTarget> =
        dataSource.connection.use { c ->
            c.prepareStatement(TARGETS).use { st ->
                st.setLong(1, seriesId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val season = rs.getInt(2).takeUnless { rs.wasNull() }
                            val episode = rs.getInt(3).takeUnless { rs.wasNull() }
                            if (season != null && episode != null) {
                                add(EpisodeTarget(rs.getLong(1), season, episode, rs.getInt(4).takeUnless { rs.wasNull() }))
                            }
                        }
                    }
                }
            }
        }

    /** After an add-on settings change: everything is reloaded, not-found ones are tried right away. */
    fun markStale(provider: String) {
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE item_provider_metadata SET stale = TRUE WHERE provider = ?").use { st ->
                st.setString(1, provider)
                st.executeUpdate()
            }
        }
    }

    private fun java.sql.PreparedStatement.bind(
        itemId: Long,
        r: ProviderRecord,
    ) {
        setLong(1, itemId)
        setString(2, r.provider)
        setString(3, r.providerId)
        setString(4, r.language)
        setBoolean(5, r.overrideNfo)
        setString(6, r.fieldsJson)
    }

    private fun ids(text: String?): Map<String, String> =
        text
            ?.lineSequence()
            ?.mapNotNull { l -> l.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }
            ?.toMap()
            .orEmpty()

    /** One item (movie, series) and its library – for immediate loading after a manual assignment. */
    fun candidate(itemId: Long): Pair<Long, MetadataCandidate>? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT i.id, i.kind, i.title, i.year, $IDS, i.library_id, $CREATOR FROM item i WHERE i.id = ? AND i.kind IN $KINDS",
                ).use { st ->
                    st.setLong(1, itemId)
                    st.executeQuery().use { rs ->
                        if (!rs.next()) return null
                        rs.getLong(6) to
                            MetadataCandidate(
                                rs.getLong(1),
                                rs.getString(2),
                                rs.getString(3),
                                rs.getInt(4).takeUnless { rs.wasNull() },
                                ids(rs.getString(5)),
                                rs.getString(7),
                            )
                    }
                }
        }

    /** A manual assignment: the provider ID applies instead of the NFO ID and the search by title. */
    fun assign(
        itemId: Long,
        provider: String,
        providerId: String,
    ) {
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO item_provider_metadata (item_id, provider, provider_id, language, manual, stale) " +
                        "VALUES (?, ?, ?, '', TRUE, TRUE) ON CONFLICT (item_id) DO UPDATE SET provider = EXCLUDED.provider, " +
                        "provider_id = EXCLUDED.provider_id, manual = TRUE, stale = TRUE",
                ).use { st ->
                    st.setLong(1, itemId)
                    st.setString(2, provider)
                    st.setString(3, providerId)
                    st.executeUpdate()
                }
        }
    }

    /** Removes a manual assignment; the metadata is reloaded automatically. */
    fun unassign(itemId: Long): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE item_provider_metadata SET manual = FALSE, stale = TRUE WHERE item_id = ? AND manual").use { st ->
                st.setLong(1, itemId)
                st.executeUpdate() > 0
            }
        }

    private companion object {
        const val UPSERT =
            "INSERT INTO item_provider_metadata (item_id, provider, provider_id, language, override_nfo, fields) " +
                "VALUES (?, ?, ?, ?, ?, ?::jsonb) ON CONFLICT (item_id) DO UPDATE SET provider = EXCLUDED.provider, " +
                "provider_id = EXCLUDED.provider_id, language = EXCLUDED.language, override_nfo = EXCLUDED.override_nfo, " +
                "fields = EXCLUDED.fields, stale = FALSE, fetched_at = now()"

        const val TARGETS =
            """
            SELECT e.id, COALESCE(em.season, s.season_number), COALESCE(em.episode, e.episode_number),
                   CASE WHEN em.item_id IS NOT NULL THEN em.episode_end ELSE e.episode_end END
            FROM item s JOIN item e ON e.parent_id = s.id LEFT JOIN episode_mapping em ON em.item_id = e.id
            WHERE s.parent_id = ? AND s.kind = 'season' AND e.kind = 'episode'
            """
        const val CANDIDATES =
            """
            SELECT i.id, i.kind, i.title, i.year, $IDS, $CREATOR
            FROM item i
            WHERE i.library_id = ? AND i.kind IN $KINDS
              AND NOT EXISTS (SELECT 1 FROM item_provider_metadata m WHERE m.item_id = i.id AND m.language = ? AND NOT m.stale
                              AND (m.provider_id IS NOT NULL OR m.fetched_at > now() - interval '30 days'))
            ORDER BY i.id LIMIT ?
            """
    }
}

/** Item kinds with metadata from providers: movies, series and music (artist, album). */
internal const val KINDS = "('movie', 'series', 'artist', 'album')"

/** The album artist (the album's person or the parent artist), for searching at a music provider. */
internal const val CREATOR =
    "(SELECT p.name FROM item_person p WHERE p.item_id IN (i.id, i.parent_id) AND p.kind = 'artist' " +
        "ORDER BY p.item_id = i.id DESC, p.ord LIMIT 1)"

/** IDs from the NFO; the manual assignment comes last, so it wins in the map. */
internal const val IDS =
    "(SELECT string_agg(s.v, E'\\n' ORDER BY s.o) FROM (SELECT 0 AS o, x.provider || '=' || x.value AS v FROM external_id x " +
        "WHERE x.item_id = i.id UNION ALL SELECT 1, m.provider || '=' || m.provider_id FROM item_provider_metadata m " +
        "WHERE m.item_id = i.id AND m.manual AND m.provider_id IS NOT NULL) s)"
