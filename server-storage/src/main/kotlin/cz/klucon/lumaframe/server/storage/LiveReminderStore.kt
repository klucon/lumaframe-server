/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Timestamp
import java.time.Instant
import javax.sql.DataSource

/** A live TV programme reminder. */
data class LiveReminder(
    val stationId: Long,
    val start: Instant,
    val stop: Instant,
    val title: String,
    /** My TV evening: at the start the TV switches to the channel by itself (after a short countdown). */
    val autoSwitch: Boolean = false,
)

/** Programme reminders of the user and profile; finished programmes are deleted on read. */
class LiveReminderStore(
    private val dataSource: DataSource,
) {
    /** Upcoming and running reminders, nearest first. */
    fun list(
        userId: Long,
        profileId: Long?,
        now: Instant = Instant.now(),
    ): List<LiveReminder> =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM live_reminder WHERE stop_at < ?").use { st ->
                st.setTimestamp(1, Timestamp.from(now))
                st.executeUpdate()
            }
            c
                .prepareStatement(
                    "SELECT station_id, start_at, stop_at, title, auto_switch FROM live_reminder " +
                        "WHERE user_id = ? AND COALESCE(profile_id, 0) = ? ORDER BY start_at, station_id",
                ).use { st ->
                    st.setLong(1, userId)
                    st.setLong(2, profileId ?: 0)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    LiveReminder(
                                        rs.getLong(1),
                                        rs.getTimestamp(2).toInstant(),
                                        rs.getTimestamp(3).toInstant(),
                                        rs.getString(4),
                                        rs.getBoolean(5),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    /**
     * Stores a reminder; an existing one for the same programme only takes the new [LiveReminder.autoSwitch].
     * false = the channel does not exist or there are too many reminders.
     */
    fun add(
        userId: Long,
        profileId: Long?,
        reminder: LiveReminder,
    ): Boolean =
        dataSource.connection.use { c ->
            val count =
                c.prepareStatement("SELECT count(*) FROM live_reminder WHERE user_id = ?").use { st ->
                    st.setLong(1, userId)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                }
            count < MAX_REMINDERS &&
                c
                    .prepareStatement(
                        "INSERT INTO live_reminder (user_id, profile_id, station_id, start_at, stop_at, title, auto_switch) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (user_id, COALESCE(profile_id, (0)::bigint), station_id, start_at) " +
                            "DO UPDATE SET auto_switch = EXCLUDED.auto_switch",
                    ).use { st ->
                        st.setLong(1, userId)
                        st.setObject(2, profileId, java.sql.Types.BIGINT)
                        st.setLong(3, reminder.stationId)
                        st.setTimestamp(4, Timestamp.from(reminder.start))
                        st.setTimestamp(5, Timestamp.from(reminder.stop))
                        st.setString(6, reminder.title)
                        st.setBoolean(7, reminder.autoSwitch)
                        runCatching { st.executeUpdate() }.isSuccess
                    }
        }

    fun remove(
        userId: Long,
        profileId: Long?,
        stationId: Long,
        start: Instant,
    ) = dataSource.connection.use { c ->
        c
            .prepareStatement(
                "DELETE FROM live_reminder WHERE user_id = ? AND COALESCE(profile_id, 0) = ? AND station_id = ? AND start_at = ?",
            ).use { st ->
                st.setLong(1, userId)
                st.setLong(2, profileId ?: 0)
                st.setLong(3, stationId)
                st.setTimestamp(4, Timestamp.from(start))
                st.executeUpdate()
            }
    }

    companion object {
        const val MAX_REMINDERS = 200
    }
}
