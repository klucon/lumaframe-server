/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Timestamp
import java.time.Instant
import javax.sql.DataSource

/** A channel in a guide source (XMLTV) with the programme currently on. */
data class LiveGuideChannel(
    val id: String,
    val name: String,
    val source: Int,
    val now: String?,
)

/** Guide source channels for manually assigning a guide to a channel in the admin. */
class LiveGuideChannelStore(
    private val dataSource: DataSource,
) {
    /** Replaces the channel list (id → name, source order). */
    fun replace(channels: Map<String, Pair<String, Int>>) =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                c.createStatement().use { it.executeUpdate("DELETE FROM live_guide_channel") }
                c.prepareStatement("INSERT INTO live_guide_channel (id, name, source) VALUES (?, ?, ?)").use { st ->
                    channels.forEach { (id, value) ->
                        st.setString(1, id)
                        st.setString(2, value.first)
                        st.setInt(THIRD, value.second)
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

    /** Channels whose ID or name contains [query] (case-insensitive), with the programme currently on. */
    fun search(
        query: String,
        limit: Int,
        now: Instant = Instant.now(),
    ): List<LiveGuideChannel> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT g.id, g.name, g.source, (SELECT p.title FROM live_programme p WHERE p.epg_id = g.id " +
                        "AND p.start_at <= ? AND p.stop_at > ? LIMIT 1) FROM live_guide_channel g " +
                        "WHERE g.id ILIKE ? OR g.name ILIKE ? ORDER BY g.name, g.source LIMIT ?",
                ).use { st ->
                    val like = "%" + query.replace("\\", "").replace("%", "").replace("_", "") + "%"
                    st.setTimestamp(1, Timestamp.from(now))
                    st.setTimestamp(2, Timestamp.from(now))
                    st.setString(THIRD, like)
                    st.setString(FOURTH, like)
                    st.setInt(FIFTH, limit)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    LiveGuideChannel(rs.getString(1), rs.getString(2), rs.getInt(THIRD), rs.getString(FOURTH)),
                                )
                            }
                        }
                    }
                }
        }

    private companion object {
        const val THIRD = 3
        const val FOURTH = 4
        const val FIFTH = 5
    }
}
