/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource

/** A notification kind; [admin] = only for administrators in the main profile. */
enum class NotificationKind(
    val code: String,
    val admin: Boolean,
) {
    NEW_EPISODE("new-episode", false),
    DOWNLOADED("downloaded", true),
    DOWNLOAD_FAILED("download-failed", true),
    DISK_LOW("disk-low", true),
    FOLDER_MISSING("folder-missing", true),
    TASK_FAILED("task-failed", true),
    LIVE_OUTAGE("live-outage", true),
    RECORDED("recorded", false),
    RECORDING_FAILED("recording-failed", false),
    REQUEST_NEW("request-new", true),
    REQUEST_ANSWERED("request-answered", false),
    ;

    companion object {
        fun of(code: String): NotificationKind? = entries.firstOrNull { it.code == code }

        /** Kinds the user can receive. */
        fun available(admin: Boolean): List<NotificationKind> = entries.filter { admin || !it.admin }
    }
}

/** A stored notification; the client composes the text by kind. */
data class Notification(
    val id: Long,
    val kind: NotificationKind,
    val subject: String,
    val detail: String?,
    val amount: Int,
    val itemId: Long?,
    val at: Instant,
    val read: Boolean,
    /** Where the notification leads when it has no title: a library (sorted by date added) or an add-on page. */
    val link: NotificationLink = NotificationLink(),
)

/** The target of a notification without a title (big test 27. 12.). */
data class NotificationLink(
    val libraryId: Long? = null,
    val extensionId: String? = null,
)

/** Whose notifications: account, active profile, whether it sees operational notifications, and the libraries it may access. */
data class NotificationReader(
    val userId: Long,
    val profileId: Long?,
    val admin: Boolean,
    val libraries: Collection<Long>,
)

/** User notifications: creation, reading, preferences and ongoing server problems. */
class NotificationStore(
    private val dataSource: DataSource,
) {
    /** Recent notifications, newest first. */
    fun list(reader: NotificationReader): List<Notification> =
        run(
            "SELECT n.id, n.kind, n.subject, n.detail, n.amount, n.item_id, n.created_at, n.read_at IS NOT NULL, " +
                "n.library_id, n.extension_id " +
                "FROM notification n LEFT JOIN item i ON i.id = n.item_id " +
                "WHERE n.user_id = ? AND COALESCE(n.profile_id, 0) = ? AND n.kind = ANY (?) " +
                "AND (i.id IS NULL OR i.library_id = ANY (?)) ORDER BY n.created_at DESC, n.id DESC LIMIT $LIST_LIMIT",
            { c -> listOf(reader.userId, reader.profileId ?: 0, c.kinds(reader.admin), c.ids(reader.libraries)) },
        ) { st ->
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val kind = NotificationKind.of(rs.getString(2)) ?: continue
                        add(
                            Notification(
                                rs.getLong(1),
                                kind,
                                rs.getString(3),
                                rs.getString(4),
                                rs.getInt(5),
                                rs.getLong(6).takeUnless { rs.wasNull() },
                                rs.getTimestamp(7).toInstant(),
                                rs.getBoolean(8),
                                NotificationLink(rs.getLong(9).takeUnless { rs.wasNull() }, rs.getString(10)),
                            ),
                        )
                    }
                }
            }
        }

    /** Marks notifications up to [upTo] (inclusive) as read; newer ones the user has not seen yet stay. */
    fun markRead(
        userId: Long,
        profileId: Long?,
        upTo: Long,
    ) = run(
        "UPDATE notification SET read_at = now() WHERE user_id = ? AND COALESCE(profile_id, 0) = ? AND id <= ? AND read_at IS NULL",
        { listOf(userId, profileId ?: 0, upTo) },
    ) { it.executeUpdate() }

    /** Deletes one notification of the user ([id]), or all of them (null). */
    fun delete(
        userId: Long,
        profileId: Long?,
        id: Long?,
    ) = run(
        // "all" only for null – id 0 does not mean all
        if (id == null) {
            "DELETE FROM notification WHERE user_id = ? AND COALESCE(profile_id, 0) = ?"
        } else {
            "DELETE FROM notification WHERE user_id = ? AND COALESCE(profile_id, 0) = ? AND id = ?"
        },
        { listOfNotNull(userId, profileId ?: 0, id) },
    ) { it.executeUpdate() }

    /** Kinds the user disabled. */
    fun muted(userId: Long): Set<NotificationKind> =
        run("SELECT kind FROM notification_muted WHERE user_id = ?", { listOf(userId) }) { st ->
            st.executeQuery().use { rs -> buildSet { while (rs.next()) NotificationKind.of(rs.getString(1))?.let(::add) } }
        }

    fun setEnabled(
        userId: Long,
        kind: NotificationKind,
        enabled: Boolean,
    ) = run(
        if (enabled) {
            "DELETE FROM notification_muted WHERE user_id = ? AND kind = ?"
        } else {
            "INSERT INTO notification_muted (user_id, kind) VALUES (?, ?) ON CONFLICT DO NOTHING"
        },
        { listOf(userId, kind.code) },
    ) { it.executeUpdate() }

    /** Notifies all administrators who have not disabled the kind. */
    fun notifyAdmins(
        kind: NotificationKind,
        subject: String,
        detail: String? = null,
        amount: Int = 1,
        link: NotificationLink = NotificationLink(),
    ) {
        dataSource.connection.use { insertForAdmins(it, kind, subject, detail, amount, link) }
    }

    /** Notifies one user in the main profile, unless they disabled the kind. */
    fun notifyUser(
        userId: Long,
        kind: NotificationKind,
        subject: String,
        detail: String?,
    ) = run(
        "INSERT INTO notification (user_id, kind, subject, detail) SELECT ?, ?, ?, ? " +
            "WHERE NOT EXISTS (SELECT 1 FROM notification_muted m WHERE m.user_id = ? AND m.kind = ?)",
        { listOf(userId, kind.code, subject.take(MAX_TEXT), detail?.take(MAX_TEXT), userId, kind.code) },
    ) { it.executeUpdate() }

    /** The start of the problem [key]: notifies administrators only once, until [resolved] ends it. Returns whether it notified. */
    fun problem(
        key: String,
        kind: NotificationKind,
        subject: String,
        detail: String? = null,
        link: NotificationLink = NotificationLink(),
    ): Boolean =
        // The problem record and the notification at once – after an insert error the problem is not stored without a notification.
        dataSource.inTransaction { c ->
            val fresh =
                c.execute("INSERT INTO notification_problem (problem_key) VALUES (?) ON CONFLICT DO NOTHING", listOf(key)) == 1
            if (fresh) insertForAdmins(c, kind, subject, detail, 1, link)
            fresh
        }

    /** The problem [key] ended. */
    fun resolved(key: String) {
        run("DELETE FROM notification_problem WHERE problem_key = ?", { listOf(key) }) { it.executeUpdate() }
    }

    /**
     * Notifies about episodes added before [before] (a moment to fill in titles). A series is followed by whoever watched or
     * started one of its episodes in the last year, or has it in My list. Several episodes of a series = one notification.
     * Returns the count.
     */
    fun announceEpisodes(before: Instant = Instant.now().minus(SETTLE)): Int =
        run(ANNOUNCE, { listOf(Timestamp.from(before), NotificationKind.NEW_EPISODE.code, NotificationKind.NEW_EPISODE.code) }) {
            it.executeUpdate()
        }

    /** Deletes notifications older than [RETENTION]. */
    fun purge(now: Instant = Instant.now()) {
        run("DELETE FROM notification WHERE created_at < ?", { listOf(Timestamp.from(now.minus(RETENTION))) }) { it.executeUpdate() }
    }

    private fun insertForAdmins(
        c: Connection,
        kind: NotificationKind,
        subject: String,
        detail: String?,
        amount: Int,
        link: NotificationLink,
    ) = c.execute(
        "INSERT INTO notification (user_id, kind, subject, detail, amount, library_id, extension_id) " +
            "SELECT u.id, ?, ?, ?, ?, ?, ? FROM user_account u WHERE u.role = 'admin' AND NOT u.disabled " +
            "AND NOT EXISTS (SELECT 1 FROM notification_muted m WHERE m.user_id = u.id AND m.kind = ?)",
        listOf(kind.code, subject.take(MAX_TEXT), detail?.take(MAX_TEXT), amount, link.libraryId, link.extensionId, kind.code),
    )

    private fun <T> run(
        sql: String,
        values: (Connection) -> List<Any?>,
        read: (PreparedStatement) -> T,
    ): T =
        dataSource.connection.use { c ->
            c.prepareStatement(sql).use { st ->
                st.bind(values(c))
                read(st)
            }
        }

    companion object {
        val RETENTION: Duration = Duration.ofDays(60)
        private val SETTLE: Duration = Duration.ofMinutes(10)
        private const val LIST_LIMIT = 100
        private const val MAX_TEXT = 300

        private val ANNOUNCE =
            """
            WITH fresh AS (
                UPDATE item SET announced = TRUE WHERE kind = 'episode' AND NOT announced AND added_at < ?
                RETURNING id, parent_id, title, season_number, episode_number
            ), episode AS (
                SELECT f.id, f.title, COALESCE(s.parent_id, f.parent_id) AS series_id,
                       COALESCE(f.season_number, s.season_number) AS season, f.episode_number AS number
                FROM fresh f LEFT JOIN item s ON s.id = f.parent_id AND s.kind = 'season'
                WHERE EXISTS (SELECT 1 FROM media_file m WHERE m.item_id = f.id)
            ), follower AS (
                SELECT d.user_id, d.profile_id, COALESCE(s.parent_id, w.parent_id) AS series_id
                FROM user_item_data d JOIN item w ON w.id = d.item_id AND w.kind = 'episode'
                LEFT JOIN item s ON s.id = w.parent_id AND s.kind = 'season'
                WHERE (d.played OR d.position_ms > 0) AND d.last_played_at > now() - interval '1 year'
                UNION
                SELECT user_id, profile_id, item_id FROM favorite WHERE item_id IS NOT NULL
            )
            INSERT INTO notification (user_id, profile_id, kind, subject, detail, amount, item_id)
            SELECT f.user_id, f.profile_id, ?, series.title,
                   CASE WHEN count(*) = 1 THEN
                       min(CASE WHEN e.season IS NOT NULL AND e.number IS NOT NULL
                           THEN 'S' || lpad(e.season::text, greatest(2, length(e.season::text)), '0') ||
                                'E' || lpad(e.number::text, greatest(2, length(e.number::text)), '0') || ' · ' || e.title
                           ELSE e.title END) END,
                   count(*), CASE WHEN count(*) = 1 THEN min(e.id) ELSE series.id END
            FROM follower f JOIN episode e USING (series_id) JOIN item series ON series.id = f.series_id AND series.kind = 'series'
            JOIN user_account u ON u.id = f.user_id AND NOT u.disabled
            WHERE NOT EXISTS (SELECT 1 FROM notification_muted m WHERE m.user_id = f.user_id AND m.kind = ?)
              AND NOT EXISTS (SELECT 1 FROM user_item_data d WHERE d.item_id = e.id AND d.user_id = f.user_id
                  AND COALESCE(d.profile_id, 0) = COALESCE(f.profile_id, 0) AND d.played)
            GROUP BY f.user_id, f.profile_id, series.id, series.title
            """.trimIndent()
    }
}

private fun Connection.execute(
    sql: String,
    values: List<Any?>,
): Int =
    prepareStatement(sql).use { st ->
        st.bind(values)
        st.executeUpdate()
    }

private fun PreparedStatement.bind(values: List<Any?>) = values.forEachIndexed { i, v -> setObject(i + 1, v) }

private fun Connection.kinds(admin: Boolean) = createArrayOf("text", NotificationKind.available(admin).map { it.code }.toTypedArray())

private fun Connection.ids(ids: Collection<Long>) = createArrayOf("bigint", ids.toTypedArray())
