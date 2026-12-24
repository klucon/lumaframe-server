/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource

/**
 * A server event: [kind] = server | addon | scan | login | playback, [level] = info | error. [subject] is what the event
 * is about (library, add-on, user name) and is shown before the text.
 */
data class ServerEvent(
    val at: Instant,
    val kind: String,
    val level: String,
    val subject: String?,
    val text: EventText,
)

/**
 * The server event log. Its own table holds only what is not recorded elsewhere (server start, add-on
 * installation, viewer reports); the listing adds finished scans, add-on errors and failed sign-ins from their tables.
 */
class ServerEventStore(
    private val dataSource: DataSource,
) {
    fun record(
        kind: String,
        text: EventText,
        error: Boolean = false,
    ) {
        dataSource.connection.use { c ->
            c.prepareStatement("INSERT INTO server_event (kind, level, message, code, params) VALUES (?, ?, ?, ?, ?::jsonb)").use { st ->
                st.setString(1, kind)
                st.setString(2, if (error) "error" else "info")
                st.setString(THIRD, text.message.take(MAX_MESSAGE))
                st.setString(FOURTH, text.code)
                st.setString(FIFTH, EventText.encode(text.params))
                st.executeUpdate()
            }
        }
    }

    /** Server start: writes an event and purges events older than [RETENTION]. */
    fun started(version: String) {
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM server_event WHERE at < ?").use { st ->
                st.setTimestamp(1, Timestamp.from(Instant.now().minus(RETENTION)))
                st.executeUpdate()
            }
        }
        record("server", EventText.of("server.started", "Server started (version {version})", "version" to version))
    }

    /** The last [limit] events within [RETENTION], newest first; [kind] = only one kind. */
    fun recent(
        limit: Int,
        kind: String? = null,
    ): List<ServerEvent> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT at, kind, level, subject, message, code, params FROM ($EVENTS) e " +
                        "WHERE at >= ? AND (? = '' OR kind = ?) ORDER BY at DESC LIMIT ?",
                ).use { st ->
                    st.setTimestamp(1, Timestamp.from(Instant.now().minus(RETENTION)))
                    st.setString(2, kind.orEmpty())
                    st.setString(THIRD, kind.orEmpty())
                    st.setInt(FOURTH, limit)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                val text = EventText(rs.getString(SIXTH), EventText.decode(rs.getString(SEVENTH)), rs.getString(FIFTH))
                                add(
                                    ServerEvent(
                                        rs.getTimestamp(1).toInstant(),
                                        rs.getString(2),
                                        rs.getString(THIRD),
                                        rs.getString(FOURTH),
                                        text,
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    companion object {
        val RETENTION: Duration = Duration.ofDays(90)
        private const val MAX_MESSAGE = 1000
        private const val THIRD = 3
        private const val FOURTH = 4
        private const val FIFTH = 5
        private const val SIXTH = 6
        private const val SEVENTH = 7

        private val EVENTS =
            """
            SELECT at, kind, level, NULL AS subject, message, code, params FROM server_event
            UNION ALL
            SELECT s.finished_at, 'scan', CASE WHEN s.state = 'failed' THEN 'error' ELSE 'info' END, l.name,
                   CASE WHEN s.state = 'failed' THEN coalesce(s.error, 'scan failed')
                        ELSE 'scan finished, files ' || s.files_seen || ', new ' || s.items_found || ', removed ' || s.items_removed END,
                   CASE WHEN s.state = 'failed' AND s.error IS NULL THEN 'scan.failed'
                        WHEN s.state = 'failed' THEN NULL ELSE 'scan.finished' END,
                   CASE WHEN s.state = 'failed' THEN '{}'::jsonb
                        ELSE jsonb_build_object('files', s.files_seen::text, 'new', s.items_found::text,
                                                'removed', s.items_removed::text) END
              FROM library_scan s JOIN library l ON l.id = s.library_id
             WHERE s.state IN ('done', 'failed') AND s.finished_at IS NOT NULL
            UNION ALL
            SELECT at, 'addon', level, extension_id, message, code, params FROM extension_event WHERE level = 'error'
            UNION ALL
            SELECT created_at, 'login', 'error', username, 'failed sign-in from ' || ip, 'login.failed', jsonb_build_object('ip', ip)
              FROM login_attempt WHERE NOT success
            """.trimIndent()
    }
}
