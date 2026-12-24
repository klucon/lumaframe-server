/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource

/** A job taken for processing. */
data class Job(
    val id: Long,
    val type: String,
    val payload: String,
    val attempts: Int,
    val maxAttempts: Int,
)

/** Job state in the queue. */
enum class JobState { QUEUED, RUNNING, DONE, FAILED }

/**
 * Background job queue in PostgreSQL. A job is always taken by only one worker thanks to
 * `FOR UPDATE SKIP LOCKED`; jobs in progress during a server crash are returned to the queue by [recoverStale].
 */
class JobQueue(
    private val dataSource: DataSource,
) {
    fun enqueue(
        type: String,
        payload: String = "{}",
        priority: Int = 0,
        runAt: Instant = Instant.now(),
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    ): Long =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO job (type, payload, priority, run_at, max_attempts) VALUES (?, ?::jsonb, ?, ?, ?) RETURNING id",
                ).use { st ->
                    st.setString(1, type)
                    st.setString(2, payload)
                    st.setInt(3, priority)
                    st.setTimestamp(4, Timestamp.from(runAt))
                    st.setInt(5, maxAttempts)
                    st.executeQuery().use { rs ->
                        rs.next()
                        rs.getLong(1)
                    }
                }
        }

    /** Takes the most important ready job, or returns null when there is none. */
    fun claim(worker: String): Job? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    """
                    UPDATE job SET state = 'running', locked_by = ?, locked_at = now(), attempts = attempts + 1
                    WHERE id = (
                        SELECT id FROM job WHERE state = 'queued' AND run_at <= now()
                        ORDER BY priority DESC, id FOR UPDATE SKIP LOCKED LIMIT 1
                    )
                    RETURNING id, type, payload::text, attempts, max_attempts
                    """.trimIndent(),
                ).use { st ->
                    st.setString(1, worker)
                    st.executeQuery().use { rs -> if (rs.next()) rs.toJob() else null }
                }
        }

    fun complete(id: Long) {
        update("UPDATE job SET state = 'done', finished_at = now(), locked_by = NULL, locked_at = NULL WHERE id = ?", id)
    }

    /** Failure: the job is retried after [retryAfter] until it runs out of attempts, then it ends as FAILED. */
    fun fail(
        id: Long,
        error: String,
        retryAfter: Duration = Duration.ofMinutes(1),
    ) {
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    """
                    UPDATE job SET last_error = ?, locked_by = NULL, locked_at = NULL,
                        state = CASE WHEN attempts >= max_attempts THEN 'failed' ELSE 'queued' END,
                        run_at = CASE WHEN attempts >= max_attempts THEN run_at ELSE now() + make_interval(secs => ?) END,
                        finished_at = CASE WHEN attempts >= max_attempts THEN now() ELSE NULL END
                    WHERE id = ?
                    """.trimIndent(),
                ).use { st ->
                    st.setString(1, error.take(MAX_ERROR_LENGTH))
                    st.setDouble(2, retryAfter.toMillis() / MILLIS_PER_SECOND)
                    st.setLong(3, id)
                    st.executeUpdate()
                }
        }
    }

    /** Returns to the queue jobs left in the RUNNING state longer than [olderThan] (for example after a server crash). */
    fun recoverStale(olderThan: Duration = Duration.ZERO): Int =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    // A job that repeatedly crashes the server must not run forever – after running out of attempts it ends as FAILED.
                    "UPDATE job SET locked_by = NULL, locked_at = NULL, " +
                        "state = CASE WHEN attempts >= max_attempts THEN 'failed' ELSE 'queued' END, " +
                        "finished_at = CASE WHEN attempts >= max_attempts THEN now() ELSE NULL END, " +
                        "last_error = CASE WHEN attempts >= max_attempts THEN 'Interrupted on every attempt' ELSE last_error END " +
                        "WHERE state = 'running' AND locked_at <= now() - make_interval(secs => ?)",
                ).use { st ->
                    st.setDouble(1, olderThan.toMillis() / MILLIS_PER_SECOND)
                    st.executeUpdate()
                }
        }

    fun state(id: Long): JobState? =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT state FROM job WHERE id = ?").use { st ->
                st.setLong(1, id)
                st.executeQuery().use { rs -> if (rs.next()) JobState.valueOf(rs.getString(1).uppercase()) else null }
            }
        }

    private fun update(
        sql: String,
        id: Long,
    ) {
        dataSource.connection.use { c ->
            c.prepareStatement(sql).use { st ->
                st.setLong(1, id)
                st.executeUpdate()
            }
        }
    }

    private fun ResultSet.toJob() =
        Job(
            id = getLong("id"),
            type = getString("type"),
            payload = getString("payload"),
            attempts = getInt("attempts"),
            maxAttempts = getInt("max_attempts"),
        )

    private companion object {
        const val DEFAULT_MAX_ATTEMPTS = 3
        const val MAX_ERROR_LENGTH = 4000
        const val MILLIS_PER_SECOND = 1000.0
    }
}
