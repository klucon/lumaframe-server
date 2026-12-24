/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection

/**
 * User data of the channels [from] move to [target] before the merged channels vanish – otherwise
 * deleting the channel would take them away (favourites, reminders, recording rules) or detach them (recordings, watch history).
 * A row that would violate uniqueness on the target channel stays and vanishes with the channel (the target already has it).
 */
internal fun inheritUserData(
    c: Connection,
    target: Long,
    from: Collection<Long>,
) {
    if (from.isEmpty()) return
    USER_DATA.forEach { sql ->
        c.prepareStatement(sql).use { st ->
            st.setLong(1, target)
            st.setArray(2, c.createArrayOf("bigint", from.toTypedArray()))
            if (sql.contains("t.station_id = ?")) st.setLong(3, target)
            st.executeUpdate()
        }
    }
}

private val USER_DATA =
    listOf(
        "UPDATE favorite f SET station_id = ? WHERE f.station_id = ANY (?) AND NOT EXISTS (SELECT 1 FROM favorite t " +
            "WHERE t.station_id = ? AND t.user_id = f.user_id AND COALESCE(t.profile_id, 0) = COALESCE(f.profile_id, 0))",
        "UPDATE live_reminder f SET station_id = ? WHERE f.station_id = ANY (?) AND NOT EXISTS (SELECT 1 FROM live_reminder t " +
            "WHERE t.station_id = ? AND t.user_id = f.user_id AND COALESCE(t.profile_id, 0) = COALESCE(f.profile_id, 0) " +
            "AND t.start_at = f.start_at)",
        "UPDATE live_recording_rule f SET station_id = ? WHERE f.station_id = ANY (?) AND NOT EXISTS " +
            "(SELECT 1 FROM live_recording_rule t WHERE t.station_id = ? AND t.title = f.title)",
        "UPDATE live_recording f SET station_id = ? WHERE f.station_id = ANY (?) AND NOT EXISTS " +
            "(SELECT 1 FROM live_recording t WHERE t.station_id = ? AND t.start_at = f.start_at)",
        "UPDATE live_watch_history SET station_id = ? WHERE station_id = ANY (?)",
    )
