/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import javax.sql.DataSource

/** History cleanup: finished tasks and old library scans would otherwise grow without limit. */
class HistoryCleanup(
    private val dataSource: DataSource,
) {
    /**
     * Deletes finished tasks older than 30 days, scans older than 90 days (each library keeps its last scan) and metadata history
     * older than a year. Returns the row count.
     */
    fun purge(): Int =
        dataSource.connection.use { c ->
            listOf(JOBS_SQL, SCANS_SQL, METADATA_SQL).sumOf { sql -> c.prepareStatement(sql).use { it.executeUpdate() } }
        }

    private companion object {
        const val JOBS_SQL =
            "DELETE FROM job WHERE state IN ('done', 'failed') AND finished_at < now() - interval '30 days'"
        const val SCANS_SQL =
            "DELETE FROM library_scan s WHERE s.finished_at < now() - interval '90 days' " +
                "AND s.id <> (SELECT max(l.id) FROM library_scan l WHERE l.library_id = s.library_id)"

        /** Metadata history is kept for a year. */
        const val METADATA_SQL = "DELETE FROM item_metadata_change WHERE changed_at < now() - interval '365 days'"
    }
}
