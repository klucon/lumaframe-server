/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Types
import java.time.Instant
import javax.sql.DataSource

/** The result of a live TV source check. */
data class LiveCheck(
    /** ok = streams smoothly, stall = stalls, dead = does not stream. */
    val status: String,
    val codec: String?,
    val width: Int?,
    val height: Int?,
    val at: Instant,
)

/** Storing source check results. */
class LiveCheckStore(
    private val dataSource: DataSource,
) {
    fun save(
        channelId: Long,
        status: String,
        codec: String?,
        width: Int?,
        height: Int?,
    ) = dataSource.connection.use { c ->
        c
            .prepareStatement(
                "UPDATE live_channel SET check_status = ?, check_codec = coalesce(?, check_codec), " +
                    "check_width = coalesce(?, check_width), check_height = coalesce(?, check_height), checked_at = now() WHERE id = ?",
            ).use { st ->
                st.setString(1, status)
                st.setString(2, codec)
                st.setObject(3, width, Types.INTEGER)
                st.setObject(4, height, Types.INTEGER)
                st.setLong(5, channelId)
                st.executeUpdate()
            }
    }

    /** Puts a channel into the manual check queue; one already queued stays. */
    fun enqueue(stationId: Long) =
        dataSource.connection.use { c ->
            c.prepareStatement("INSERT INTO live_check_queue (station_id) VALUES (?) ON CONFLICT DO NOTHING").use { st ->
                st.setLong(1, stationId)
                st.executeUpdate()
            }
        }

    fun dequeue(stationId: Long) =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM live_check_queue WHERE station_id = ?").use { st ->
                st.setLong(1, stationId)
                st.executeUpdate()
            }
        }

    /** Channels waiting for a check, oldest first. */
    fun queued(): List<Long> =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT station_id FROM live_check_queue ORDER BY queued_at").use { st ->
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
            }
        }
}
