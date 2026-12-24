/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import javax.sql.DataSource

/** A series episode in the Media manager: numbers from the file, manual assignment and the title at the provider. */
data class LocalEpisode(
    val itemId: Long,
    val path: String,
    val season: Int?,
    val episode: Int?,
    val episodeEnd: Int?,
    /** The manual assignment; null = by the file. */
    val mappedSeason: Int?,
    val mappedEpisode: Int?,
    val mappedEnd: Int?,
    /** Episode title at the provider (null = no metadata). */
    val providerTitle: String?,
)

/** Manual assignment of series episodes. */
class EpisodeMappingStore(
    private val dataSource: DataSource,
) {
    /** Series episodes in season and episode order from the files. */
    fun episodes(seriesId: Long): List<LocalEpisode> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT e.id, e.path, e.season_number, e.episode_number, e.episode_end, em.season, em.episode, em.episode_end, " +
                        "m.fields ->> 'title' FROM item s JOIN item e ON e.parent_id = s.id " +
                        "LEFT JOIN episode_mapping em ON em.item_id = e.id LEFT JOIN item_provider_metadata m ON m.item_id = e.id " +
                        "WHERE s.parent_id = ? AND e.kind = 'episode' ORDER BY e.season_number NULLS " +
                        "LAST, e.episode_number NULLS LAST, e.path",
                ).use { st ->
                    st.setLong(1, seriesId)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                fun int(i: Int) = rs.getInt(i).takeUnless { rs.wasNull() }
                                add(
                                    LocalEpisode(
                                        rs.getLong(1),
                                        rs.getString(2),
                                        int(3),
                                        int(4),
                                        int(5),
                                        int(6),
                                        int(7),
                                        int(8),
                                        rs.getString(9),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    /** Stores an episode assignment; returns the series id, or null when the item is not a series episode. */
    fun set(
        itemId: Long,
        season: Int,
        episode: Int,
        episodeEnd: Int?,
    ): Long? {
        val series = seriesOf(itemId) ?: return null
        // The assignment and the season recount at once.
        dataSource.inTransaction { c ->
            c
                .prepareStatement(
                    "INSERT INTO episode_mapping (item_id, season, episode, episode_end) VALUES (?, ?, ?, ?) " +
                        "ON CONFLICT (item_id) DO UPDATE SET season = EXCLUDED.season, episode = " +
                        "EXCLUDED.episode, episode_end = EXCLUDED.episode_end",
                ).use { st ->
                    st.setLong(1, itemId)
                    st.setInt(2, season)
                    st.setInt(3, episode)
                    st.setObject(4, episodeEnd?.takeIf { it > episode }, java.sql.Types.INTEGER)
                    st.executeUpdate()
                }
            MappedSeasons.place(c)
        }
        return series
    }

    /** Removes an episode assignment; returns the series id, or null when there was no assignment. */
    fun clear(itemId: Long): Long? {
        val series = seriesOf(itemId)
        val removed =
            dataSource.inTransaction { c ->
                c
                    .prepareStatement("DELETE FROM episode_mapping WHERE item_id = ?")
                    .use { st ->
                        st.setLong(1, itemId)
                        st.executeUpdate() > 0
                    }.also { if (it) MappedSeasons.place(c, itemId) }
            }
        return series.takeIf { removed }
    }

    /** The provider and series ID (null = the series is not matched). */
    fun seriesMatch(seriesId: Long): Pair<String, String>? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT provider, provider_id FROM item_provider_metadata WHERE item_id = ? AND provider_id IS NOT NULL",
                ).use { st ->
                    st.setLong(1, seriesId)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) to rs.getString(2) else null }
                }
        }

    private fun seriesOf(itemId: Long): Long? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT s.parent_id FROM item e JOIN item s ON s.id = e.parent_id WHERE e.id = ? " +
                        "AND e.kind = 'episode' AND s.kind = 'season'",
                ).use { st ->
                    st.setLong(1, itemId)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
                }
        }
}
