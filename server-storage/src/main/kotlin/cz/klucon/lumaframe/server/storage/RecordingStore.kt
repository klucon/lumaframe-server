/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import javax.sql.DataSource

enum class RecordingStatus {
    SCHEDULED,
    RECORDING,
    DONE,

    /** Saved, but part of the programme is missing (outage, late start). */
    INCOMPLETE,
    FAILED,
    CANCELLED,
    ;

    val code: String = name.lowercase()

    /** Still to be recorded or being recorded. */
    val open: Boolean get() = this == SCHEDULED || this == RECORDING

    companion object {
        fun of(code: String) = entries.first { it.code == code }
    }
}

/** A live TV programme recording; [start] and [stop] are the programme times without padding. */
data class Recording(
    val id: Long,
    val userId: Long?,
    val ruleId: Long?,
    val stationId: Long?,
    val stationName: String,
    val programme: RecordedProgramme,
    val status: RecordingStatus,
    val error: String? = null,
    val path: String? = null,
    val sizeBytes: Long? = null,
    val createdAt: Instant,
    /** The title in the library once the scan has found it. */
    val itemId: Long? = null,
    /** Who scheduled the recording; null = the account no longer exists. */
    val userName: String? = null,
) {
    val start: Instant get() = programme.start
    val stop: Instant get() = programme.stop
}

/** Programme data the recording carries with it. */
data class RecordedProgramme(
    val title: String,
    val start: Instant,
    val stop: Instant,
    val subtitle: String? = null,
    val episode: String? = null,
    val description: String? = null,
    val category: String? = null,
)

/** Series recording: all programmes of the channel with exactly the same title. */
data class RecordingRule(
    val id: Long,
    val userId: Long,
    val stationId: Long,
    val title: String,
    val keep: Int?,
    val userName: String? = null,
    /** Days after finishing; null = the administrator's default, 0 = never. */
    val maxAgeDays: Int? = null,
    /** Days after the owner watched it; null = the administrator's default, 0 = never. */
    val watchedAgeDays: Int? = null,
)

/** Recordings and series recording rules. */
class RecordingStore(
    private val dataSource: DataSource,
) {
    /** Pending and running recordings, nearest first. */
    fun open(): List<Recording> = query("WHERE r.status IN ('scheduled', 'recording') ORDER BY r.start_at, r.id")

    /** All recordings except cancelled ones, newest programme first. */
    fun all(): List<Recording> = query("WHERE r.status <> 'cancelled' ORDER BY r.start_at DESC, r.id DESC LIMIT $LIST_LIMIT")

    fun get(id: Long): Recording? = query("WHERE r.id = ?", id).firstOrNull()

    fun find(
        stationId: Long,
        start: Instant,
    ): Recording? = query("WHERE r.station_id = ? AND r.start_at = ?", stationId, start).firstOrNull()

    /** Saved recordings of a rule, newest first. */
    fun saved(ruleId: Long): List<Recording> =
        query("WHERE r.rule_id = ? AND r.status IN ('done', 'incomplete') ORDER BY r.start_at DESC, r.id DESC", ruleId)

    /**
     * Schedules a programme; null = already scheduled, recorded or (for a rule) manually cancelled. A user request ([manual])
     * starts a finished recording again; the previously saved file stays in the library.
     */
    fun schedule(
        userId: Long,
        ruleId: Long?,
        station: Pair<Long, String>,
        p: RecordedProgramme,
        manual: Boolean = ruleId == null,
    ): Long? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO live_recording AS r (user_id, rule_id, station_id, station_name, title, subtitle, episode, " +
                        "description, category, start_at, stop_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                        "ON CONFLICT (station_id, start_at) DO " +
                        if (!manual) {
                            "NOTHING RETURNING id"
                        } else {
                            "UPDATE SET status = 'scheduled', error = NULL, user_id = EXCLUDED.user_id, created_at = now(), " +
                                "rule_id = EXCLUDED.rule_id, path = NULL, size_bytes = NULL, finished_at = NULL, " +
                                "title = EXCLUDED.title, stop_at = EXCLUDED.stop_at " +
                                "WHERE r.status NOT IN ('scheduled', 'recording') RETURNING id"
                        },
                ).use { st ->
                    st.bind(
                        listOf(
                            userId,
                            ruleId,
                            station.first,
                            station.second,
                            p.title.take(MAX_TEXT),
                            p.subtitle,
                            p.episode,
                            p.description,
                            p.category,
                            p.start,
                            p.stop,
                        ),
                    )
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
                }
        }

    /** The guide shifted: a new time for a pending recording. */
    fun move(
        id: Long,
        start: Instant,
        stop: Instant,
    ) = update("UPDATE live_recording SET start_at = ?, stop_at = ? WHERE id = ? AND status = 'scheduled'", start, stop, id)

    fun setStatus(
        id: Long,
        status: RecordingStatus,
        error: String? = null,
    ) = update(
        "UPDATE live_recording SET status = ?, error = ?, finished_at = CASE WHEN ? THEN NULL ELSE now() END WHERE id = ?",
        status.code,
        error,
        status.open,
        id,
    )

    fun saved(
        id: Long,
        path: String,
        sizeBytes: Long,
        complete: Boolean,
    ) = update(
        "UPDATE live_recording SET status = ?, error = NULL, path = ?, size_bytes = ?, finished_at = now() WHERE id = ?",
        (if (complete) RecordingStatus.DONE else RecordingStatus.INCOMPLETE).code,
        path,
        sizeBytes,
        id,
    )

    fun delete(id: Long) = update("DELETE FROM live_recording WHERE id = ?", id)

    fun rules(): List<RecordingRule> =
        dataSource.connection.use { c ->
            c.prepareStatement(RULES).use { st ->
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                RecordingRule(
                                    rs.getLong(1),
                                    rs.getLong(2),
                                    rs.getLong(3),
                                    rs.getString(4),
                                    rs.getInt(5).takeUnless { rs.wasNull() },
                                    rs.getString(6),
                                    rs.getInt(7).takeUnless { rs.wasNull() },
                                    rs.getInt(8).takeUnless { rs.wasNull() },
                                ),
                            )
                        }
                    }
                }
            }
        }

    /** Creates a rule, or changes what an existing one keeps (count and age limits). */
    fun saveRule(
        userId: Long,
        stationId: Long,
        title: String,
        keep: Int?,
        maxAgeDays: Int? = null,
        watchedAgeDays: Int? = null,
    ) = update(
        "INSERT INTO live_recording_rule (user_id, station_id, title, keep, max_age_days, watched_age_days) " +
            "VALUES (?, ?, ?, ?::integer, ?::integer, ?::integer) ON CONFLICT (station_id, title) DO UPDATE SET keep = EXCLUDED.keep, " +
            "max_age_days = EXCLUDED.max_age_days, watched_age_days = EXCLUDED.watched_age_days",
        userId,
        stationId,
        title.take(MAX_TEXT),
        keep,
        maxAgeDays,
        watchedAgeDays,
    )

    /** Removes a rule and its pending recordings (in one transaction); finished and running ones stay. */
    fun deleteRule(id: Long) {
        dataSource.inTransaction { c ->
            for (sql in listOf(
                "DELETE FROM live_recording WHERE rule_id = ? AND status IN ('scheduled', 'cancelled')",
                "DELETE FROM live_recording_rule WHERE id = ?",
            )) {
                c.prepareStatement(sql).use { st ->
                    st.setLong(1, id)
                    st.executeUpdate()
                }
            }
        }
    }

    internal fun query(
        condition: String,
        vararg values: Any?,
    ): List<Recording> =
        dataSource.connection.use { c ->
            c.prepareStatement("$SELECT $condition").use { st ->
                st.bind(values.toList())
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toRecording()) } }
            }
        }

    private fun update(
        sql: String,
        vararg values: Any?,
    ): Int = dataSource.connection.use { c: Connection -> c.prepareStatement(sql).use { st -> st.bind(values.toList()).executeUpdate() } }

    private companion object {
        const val LIST_LIMIT = 500
        const val MAX_TEXT = 300
        const val SELECT =
            "SELECT r.id, r.user_id, r.rule_id, r.station_id, r.station_name, r.title, r.subtitle, r.episode, r.description, " +
                "r.category, r.start_at, r.stop_at, r.status, r.error, r.path, r.size_bytes, r.created_at, m.item_id, u.display_name " +
                "FROM live_recording r LEFT JOIN media_file m ON m.path = r.path LEFT JOIN user_account u ON u.id = r.user_id"
        const val RULES =
            "SELECT r.id, r.user_id, r.station_id, r.title, r.keep, u.display_name, r.max_age_days, r.watched_age_days " +
                "FROM live_recording_rule r " +
                "JOIN user_account u ON u.id = r.user_id ORDER BY lower(r.title), r.id"
    }
}

private fun PreparedStatement.bind(values: List<Any?>): PreparedStatement {
    values.forEachIndexed { i, v -> setObject(i + 1, if (v is Instant) Timestamp.from(v) else v) }
    return this
}

private fun ResultSet.toRecording() =
    Recording(
        id = getLong("id"),
        userId = longOrNull("user_id"),
        ruleId = longOrNull("rule_id"),
        stationId = longOrNull("station_id"),
        stationName = getString("station_name"),
        programme =
            RecordedProgramme(
                title = getString("title"),
                start = getTimestamp("start_at").toInstant(),
                stop = getTimestamp("stop_at").toInstant(),
                subtitle = getString("subtitle"),
                episode = getString("episode"),
                description = getString("description"),
                category = getString("category"),
            ),
        status = RecordingStatus.of(getString("status")),
        error = getString("error"),
        path = getString("path"),
        sizeBytes = longOrNull("size_bytes"),
        createdAt = getTimestamp("created_at").toInstant(),
        itemId = longOrNull("item_id"),
        userName = getString("display_name"),
    )

private fun ResultSet.longOrNull(column: String): Long? = getLong(column).takeUnless { wasNull() }
