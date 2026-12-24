/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import javax.sql.DataSource

/** The state of a scheduled task. */
data class TaskState(
    val key: String,
    val enabled: Boolean,
    val schedule: String,
    val lastStart: Instant?,
    val lastEnd: Instant?,
    val lastOk: Boolean?,
    val lastText: EventText?,
    /** The number of days for tasks that have it (sign-in cleanup); otherwise null. */
    val days: Int? = null,
)

/** One task run in the history. */
data class TaskRun(
    val start: Instant,
    val end: Instant,
    val ok: Boolean,
    val text: EventText?,
)

/** Scheduled tasks and the history of their runs; the last [HISTORY] runs are kept for each task. */
class TaskStore(
    private val dataSource: DataSource,
) {
    /** Creates a task with the default schedule when it does not exist yet. */
    fun ensure(
        key: String,
        schedule: String,
        days: Int? = null,
    ) = dataSource.connection.use { c ->
        val insert = "INSERT INTO scheduled_task (task_key, schedule, days) VALUES (?, ?, ?) ON CONFLICT DO NOTHING"
        c.prepareStatement(insert).use { st ->
            st.setString(1, key)
            st.setString(2, schedule)
            st.setObject(COL3, days, Types.INTEGER)
            st.executeUpdate()
        }
    }

    fun get(key: String): TaskState? = all().firstOrNull { it.key == key }

    fun all(): List<TaskState> =
        dataSource.connection.use { c ->
            c.createStatement().use { st ->
                st
                    .executeQuery(
                        "SELECT task_key, enabled, schedule, last_start, last_end, last_ok, last_message, days, last_code, last_params " +
                            "FROM scheduled_task ORDER BY task_key",
                    ).use { rs -> buildList { while (rs.next()) add(rs.toState()) } }
            }
        }

    /** Enables/disables a task or changes the schedule and number of days ([days] null = unchanged); false = the task does not exist. */
    fun update(
        key: String,
        enabled: Boolean,
        schedule: String,
        days: Int? = null,
    ): Boolean =
        dataSource.connection.use { c ->
            val update = "UPDATE scheduled_task SET enabled = ?, schedule = ?, days = COALESCE(?, days) WHERE task_key = ?"
            c.prepareStatement(update).use { st ->
                st.setBoolean(1, enabled)
                st.setString(2, schedule)
                st.setObject(COL3, days, Types.INTEGER)
                st.setString(COL4, key)
                st.executeUpdate() == 1
            }
        }

    fun started(
        key: String,
        at: Instant,
    ) = dataSource.connection.use { c ->
        c.prepareStatement("UPDATE scheduled_task SET last_start = ? WHERE task_key = ?").use { st ->
            st.setTimestamp(1, Timestamp.from(at))
            st.setString(2, key)
            st.executeUpdate()
        }
    }

    /** Writes the run result to the task and the history and deletes old history. */
    fun finished(
        key: String,
        run: TaskRun,
    ) = dataSource.inTransaction { c ->
        // The task state, the run record and the history trim at once.
        val params = EventText.encode(run.text?.params.orEmpty())
        val update =
            "UPDATE scheduled_task SET last_end = ?, last_ok = ?, last_message = ?, last_code = ?, last_params = ?::jsonb WHERE task_key = ?"
        c.prepareStatement(update).use { st ->
            st.setTimestamp(1, Timestamp.from(run.end))
            st.setBoolean(2, run.ok)
            st.setString(COL3, run.text?.message)
            st.setString(COL4, run.text?.code)
            st.setString(COL5, params)
            st.setString(COL6, key)
            st.executeUpdate()
        }
        val insert =
            "INSERT INTO scheduled_task_run (task_key, started_at, ended_at, ok, message, code, params) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)"
        c.prepareStatement(insert).use { st ->
            st.setString(1, key)
            st.setTimestamp(2, Timestamp.from(run.start))
            st.setTimestamp(COL3, Timestamp.from(run.end))
            st.setBoolean(COL4, run.ok)
            st.setString(COL5, run.text?.message)
            st.setString(COL6, run.text?.code)
            st.setString(COL7, params)
            st.executeUpdate()
        }
        c
            .prepareStatement(
                "DELETE FROM scheduled_task_run WHERE task_key = ? AND id NOT IN " +
                    "(SELECT id FROM scheduled_task_run WHERE task_key = ? ORDER BY started_at DESC LIMIT $HISTORY)",
            ).use { st ->
                st.setString(1, key)
                st.setString(2, key)
                st.executeUpdate()
            }
    }

    /** The task's last runs, newest first. */
    fun runs(key: String): List<TaskRun> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT started_at, ended_at, ok, message, code, params FROM scheduled_task_run " +
                        "WHERE task_key = ? ORDER BY started_at DESC",
                ).use { st ->
                    st.setString(1, key)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    TaskRun(
                                        rs.getTimestamp(1).toInstant(),
                                        rs.getTimestamp(2).toInstant(),
                                        rs.getBoolean(COL3),
                                        rs.text(COL4),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    private fun ResultSet.toState() =
        TaskState(
            getString(1),
            getBoolean(2),
            getString(COL3),
            getTimestamp(COL4)?.toInstant(),
            getTimestamp(COL5)?.toInstant(),
            getBoolean(COL6).takeIf { !wasNull() },
            getString(COL7)?.let { EventText(getString(COL9), EventText.decode(getString(COL10)), it) },
            getInt(COL8).takeIf { !wasNull() },
        )

    /** The text from the columns message, code, params starting at [first]; null without a message. */
    private fun ResultSet.text(first: Int): EventText? =
        getString(first)?.let { EventText(getString(first + 1), EventText.decode(getString(first + 2)), it) }

    companion object {
        const val HISTORY = 20
        private const val COL3 = 3
        private const val COL4 = 4
        private const val COL5 = 5
        private const val COL6 = 6
        private const val COL7 = 7
        private const val COL8 = 8
        private const val COL9 = 9
        private const val COL10 = 10
    }
}
