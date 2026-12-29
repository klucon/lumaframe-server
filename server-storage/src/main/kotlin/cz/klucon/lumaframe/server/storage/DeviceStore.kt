/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.Instant
import javax.sql.DataSource

/** The capabilities of a signed-in device as JSON documents of the API layer. */
data class DeviceInfo(
    /** What the device declared at its last playback request. */
    val declared: String?,
    /** The device's own report: name, model and results of playback tests. */
    val report: String?,
    val reportAt: Instant?,
)

/** Device capabilities kept with the session of the device. */
class DeviceStore(
    private val dataSource: DataSource,
) {
    /** Saves the declared capabilities only when they changed, so playback does not write on every request. */
    fun declare(
        tokenHash: String,
        json: String,
    ) = dataSource.connection.use { c ->
        c
            .prepareStatement(
                "UPDATE user_session SET device_declared = ?::jsonb WHERE token_hash = ? AND device_declared IS DISTINCT FROM ?::jsonb",
            ).use { st ->
                st.setString(1, json)
                st.setString(2, tokenHash)
                st.setString(3, json)
                st.executeUpdate()
            }
    }

    fun report(
        tokenHash: String,
        json: String,
    ) = dataSource.connection.use { c ->
        c.prepareStatement("UPDATE user_session SET device_report = ?::jsonb, device_report_at = now() WHERE token_hash = ?").use { st ->
            st.setString(1, json)
            st.setString(2, tokenHash)
            st.executeUpdate() > 0
        }
    }

    fun get(tokenHash: String): DeviceInfo? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT device_declared::text, device_report::text, device_report_at FROM user_session WHERE token_hash = ?",
                ).use { st ->
                    st.setString(1, tokenHash)
                    st.executeQuery().use { rs ->
                        if (rs.next()) DeviceInfo(rs.getString(1), rs.getString(2), rs.getTimestamp(3)?.toInstant()) else null
                    }
                }
        }

    /** Devices of all active sessions: session id (prefix of the token hash as in the session list) → capabilities. */
    fun all(): Map<String, DeviceInfo> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT left(token_hash, ?), device_declared::text, device_report::text, device_report_at FROM user_session " +
                        "WHERE expires_at > now() AND (device_declared IS NOT NULL OR device_report IS NOT NULL)",
                ).use { st ->
                    st.setInt(1, UserAdminStore.SESSION_ID_LENGTH)
                    st.executeQuery().use { rs ->
                        buildMap {
                            while (rs.next()) {
                                put(
                                    rs.getString(1),
                                    DeviceInfo(rs.getString(2), rs.getString(3), rs.getTimestamp(4)?.toInstant()),
                                )
                            }
                        }
                    }
                }
        }
}
