/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import javax.sql.DataSource

/** A record of library scans (state, progress, error) – input for the progress on the tile and the admin. */
class ScanStore(
    private val dataSource: DataSource,
) {
    /**
     * Requests a scan: [paths] null = full, otherwise only these top-level folders (incremental).
     * A pending scan is extended (union of folders, a full one absorbs an incremental one);
     * a running one stays and the new one queues after it,
     * so changes during the scan are not lost. Returns (scan id, newly created?).
     */
    fun requestScan(
        libraryId: Long,
        paths: List<String>? = null,
    ): Pair<Long, Boolean> =
        transaction { c ->
            c.prepareStatement("SELECT pg_advisory_xact_lock(?)").use { st ->
                st.setLong(1, SCAN_LOCK_BASE + libraryId)
                st.executeQuery().close()
            }
            val queued =
                c.prepareStatement(QUEUED).use { st ->
                    st.setLong(1, libraryId)
                    st.executeQuery().use { rs ->
                        if (rs.next()) rs.getLong(1) to (rs.getArray(2)?.array as Array<*>?)?.map { it.toString() } else null
                    }
                }
            if (queued != null) {
                val merged = if (paths == null || queued.second == null) null else (queued.second!! + paths).distinct()
                c.prepareStatement("UPDATE library_scan SET paths = ? WHERE id = ?").use { st ->
                    st.setArray(1, merged?.let { c.createArrayOf("text", it.toTypedArray()) })
                    st.setLong(2, queued.first)
                    st.executeUpdate()
                }
                queued.first to false
            } else {
                c.prepareStatement("INSERT INTO library_scan (library_id, paths) VALUES (?, ?) RETURNING id").use { st ->
                    st.setLong(1, libraryId)
                    st.setArray(2, paths?.let { c.createArrayOf("text", it.distinct().toTypedArray()) })
                    st.executeQuery().use { rs -> rs.next().let { rs.getLong(1) } }
                } to true
            }
        }

    /** Full scan findings not linked to an item: unfileable videos and empty folders. */
    fun saveFindings(
        scanId: Long,
        unplaced: List<String>,
        emptyFolders: List<String>,
    ) {
        fun arr(values: List<String>) = values.joinToString(",", "[", "]") { jsonString(it) }
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE library_scan SET findings = ?::jsonb WHERE id = ?").use { st ->
                st.setString(1, """{"unplaced":${arr(unplaced)},"emptyFolders":${arr(emptyFolders)}}""")
                st.setLong(2, scanId)
                st.executeUpdate()
            }
        }
    }

    fun startScan(scanId: Long) = exec("UPDATE library_scan SET state = 'running', started_at = now() WHERE id = ?", scanId)

    fun progress(
        scanId: Long,
        filesSeen: Int,
        itemsFound: Int,
    ) {
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE library_scan SET files_seen = ?, items_found = ? WHERE id = ?").use { st ->
                st.setInt(1, filesSeen)
                st.setInt(2, itemsFound)
                st.setLong(3, scanId)
                st.executeUpdate()
            }
        }
    }

    fun finishScan(
        scanId: Long,
        removed: Int,
    ) {
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE library_scan SET state = 'done', items_removed = ?, finished_at = now() WHERE id = ?").use { st ->
                st.setInt(1, removed)
                st.setLong(2, scanId)
                st.executeUpdate()
            }
        }
    }

    fun failScan(
        scanId: Long,
        error: String,
    ) {
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE library_scan SET state = 'failed', error = ?, finished_at = now() WHERE id = ?").use { st ->
                st.setString(1, error.take(MAX_ERROR))
                st.setLong(2, scanId)
                st.executeUpdate()
            }
        }
    }

    /** A scan left "running" after a restart ends as interrupted (the queued job is retried). */
    fun abandonRunning(): Int =
        dataSource.connection.use { c ->
            c.createStatement().use {
                it.executeUpdate("UPDATE library_scan SET state = 'queued', started_at = NULL WHERE state = 'running'")
            }
        }

    /** The last scan of each library. */
    fun latestScans(): Map<Long, ScanStatus> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT DISTINCT ON (library_id) id, library_id, state, files_seen, items_found, items_removed, error, paths, " +
                        "created_at, started_at, finished_at FROM library_scan ORDER BY library_id, id DESC",
                ).use { st -> st.executeQuery().use { rs -> buildMap { while (rs.next()) rs.toScan().let { put(it.libraryId, it) } } } }
        }

    fun scan(scanId: Long): ScanStatus? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT id, library_id, state, files_seen, items_found, items_removed, error, paths, " +
                        "created_at, started_at, finished_at " +
                        "FROM library_scan WHERE id = ?",
                ).use { st ->
                    st.setLong(1, scanId)
                    st.executeQuery().use { rs -> if (rs.next()) rs.toScan() else null }
                }
        }

    private fun java.sql.ResultSet.toScan() =
        ScanStatus(
            id = getLong("id"),
            libraryId = getLong("library_id"),
            state = getString("state"),
            filesSeen = getInt("files_seen"),
            itemsFound = getInt("items_found"),
            itemsRemoved = getInt("items_removed"),
            error = getString("error"),
            createdAt = getTimestamp("created_at").toInstant(),
            startedAt = getTimestamp("started_at")?.toInstant(),
            finishedAt = getTimestamp("finished_at")?.toInstant(),
            paths = (getArray("paths")?.array as Array<*>?)?.map { it.toString() },
        )

    private fun exec(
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

    private fun <T> transaction(block: (Connection) -> T): T =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                block(c).also { c.commit() }
            } catch (e: java.sql.SQLException) {
                c.rollback()
                throw e
            }
        }

    private companion object {
        const val MAX_ERROR = 2000
        const val SCAN_LOCK_BASE = 7_000_000_000L
        const val QUEUED = "SELECT id, paths FROM library_scan WHERE library_id = ? AND state = 'queued' ORDER BY id LIMIT 1"
    }
}

/** A string as JSON (quotes, backslashes, control characters). */
internal fun jsonString(s: String): String =
    buildString {
        append('"')
        for (ch in s) {
            when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch < ' ' -> append("\\u%04x".format(ch.code))
                else -> append(ch)
            }
        }
        append('"')
    }
