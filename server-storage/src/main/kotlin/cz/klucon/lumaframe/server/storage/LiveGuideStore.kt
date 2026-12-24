/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Timestamp
import java.time.Instant
import javax.sql.DataSource

/** A live TV guide programme. */
data class LiveProgramme(
    val epgId: String,
    val start: Instant,
    val stop: Instant,
    val title: String,
    val description: String?,
    /** Subtitle / episode title. */
    val subtitle: String? = null,
    /** Genre (the first `category` from XMLTV). */
    val category: String? = null,
    /** Episode number for display (for example "S2E5" or the provider's text). */
    val episode: String? = null,
    val year: Int? = null,
)

/** Live TV guide: programmes by channel ID in XMLTV. */
class LiveGuideStore(
    private val dataSource: DataSource,
) {
    /** Replaces the guide of the channels [epgIds] with the programmes [programmes]; deletes old programmes of all channels. */
    fun replace(
        epgIds: Collection<String>,
        programmes: List<LiveProgramme>,
        keepFrom: Instant,
    ) = dataSource.connection.use { c ->
        c.autoCommit = false
        try {
            c.prepareStatement("DELETE FROM live_programme WHERE epg_id = ANY (?) OR stop_at < ?").use { st ->
                st.setArray(1, c.createArrayOf("text", epgIds.toTypedArray()))
                st.setTimestamp(2, Timestamp.from(keepFrom))
                st.executeUpdate()
            }
            c
                .prepareStatement(
                    "INSERT INTO live_programme (epg_id, start_at, stop_at, title, description, subtitle, category, episode, year) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                        "ON CONFLICT (epg_id, start_at) DO NOTHING",
                ).use { st ->
                    programmes.forEach { p ->
                        st.setString(1, p.epgId)
                        st.setTimestamp(2, Timestamp.from(p.start))
                        st.setTimestamp(3, Timestamp.from(p.stop))
                        st.setString(4, p.title)
                        st.setString(5, p.description)
                        st.setString(COL_SUBTITLE, p.subtitle)
                        st.setString(COL_CATEGORY, p.category)
                        st.setString(COL_EPISODE, p.episode)
                        st.setObject(COL_YEAR, p.year, java.sql.Types.INTEGER)
                        st.addBatch()
                    }
                    st.executeBatch()
                }
            c.commit()
        } catch (e: java.sql.SQLException) {
            c.rollback()
            throw e
        } finally {
            // Roll back an uncommitted change (any exception) before switching autoCommit would commit it.
            c.rollback()
            c.autoCommit = true
        }
    }

    /** Programmes of the channels [epgIds] on in the time [from]–[to] (sorted by channel and start). */
    fun programmes(
        epgIds: Collection<String>,
        from: Instant,
        to: Instant,
    ): List<LiveProgramme> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT epg_id, start_at, stop_at, title, description, subtitle, category, episode, year FROM live_programme " +
                        "WHERE epg_id = ANY (?) AND stop_at > ? AND start_at < ? ORDER BY epg_id, start_at",
                ).use { st ->
                    st.setArray(1, c.createArrayOf("text", epgIds.toTypedArray()))
                    st.setTimestamp(2, Timestamp.from(from))
                    st.setTimestamp(3, Timestamp.from(to))
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    LiveProgramme(
                                        rs.getString(1),
                                        rs.getTimestamp(2).toInstant(),
                                        rs.getTimestamp(3).toInstant(),
                                        rs.getString(4),
                                        rs.getString(5),
                                        rs.getString(COL_SUBTITLE),
                                        rs.getString(COL_CATEGORY),
                                        rs.getString(COL_EPISODE),
                                        rs.getInt(COL_YEAR).takeIf { !rs.wasNull() },
                                    ),
                                )
                            }
                        }
                    }
                }
        }
}

private const val COL_SUBTITLE = 6
private const val COL_CATEGORY = 7
private const val COL_EPISODE = 8
private const val COL_YEAR = 9
