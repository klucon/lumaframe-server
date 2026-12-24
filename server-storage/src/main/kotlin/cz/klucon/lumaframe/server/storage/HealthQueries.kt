/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.Instant
import javax.sql.DataSource

/** One health check finding; [itemId] null = a finding without an item (file, folder). */
data class HealthProblem(
    val code: String,
    val itemId: Long?,
    val title: String?,
    val path: String,
    val detail: String?,
)

data class LibraryHealth(
    /** Finding counts by code (complete, also above the listing limit). */
    val counts: Map<String, Int>,
    val problems: List<HealthProblem>,
    /** Time of the last full scan the item-less findings come from; null = none yet. */
    val scannedAt: Instant?,
)

/**
 * Library health check: unidentified and non-canonical names, missing NFO or poster, inconsistencies
 * from the NFO, orphaned subtitles, unfileable videos and empty folders. Input for the Library manager.
 */
class HealthQueries(
    private val dataSource: DataSource,
) {
    fun health(
        libraryId: Long,
        limitPerCode: Int = DEFAULT_LIMIT,
    ): LibraryHealth =
        dataSource.connection.use { c ->
            val counts = linkedMapOf<String, Int>()
            val problems = mutableListOf<HealthProblem>()
            for ((code, sql) in ITEM_CHECKS) {
                count(c, sql, libraryId).takeIf { it > 0 && code != ISSUES }?.let { counts[code] = it }
                problems += rows(c, sql, libraryId, limitPerCode, code)
            }
            // inconsistencies from item_issue are counted by their actual code – in SQL, not from a listing capped by the limit
            c
                .prepareStatement(
                    "SELECT x.code, count(*) FROM (${ITEM_CHECKS.getValue(ISSUES)}) x(id, title, path, code, detail) GROUP BY 1",
                ).use { st ->
                    st.setLong(1, libraryId)
                    st.executeQuery().use { rs -> while (rs.next()) counts[rs.getString(1)] = rs.getInt(2) }
                }
            val (scannedAt, findings) = findings(c, libraryId)
            for ((code, paths) in findings.filterValues { it.isNotEmpty() }) {
                counts[code] = paths.size
                paths.take(limitPerCode).forEach { problems += HealthProblem(code, null, null, it, null) }
            }
            LibraryHealth(counts, problems, scannedAt)
        }

    private fun count(
        c: java.sql.Connection,
        sql: String,
        libraryId: Long,
    ): Int =
        c.prepareStatement("SELECT count(*) FROM ($sql) x").use { st ->
            st.setLong(1, libraryId)
            st.executeQuery().use { rs -> rs.next().let { rs.getInt(1) } }
        }

    private fun rows(
        c: java.sql.Connection,
        sql: String,
        libraryId: Long,
        limit: Int,
        code: String,
    ): List<HealthProblem> =
        c.prepareStatement("$sql ORDER BY 3 LIMIT ?").use { st ->
            st.setLong(1, libraryId)
            st.setInt(2, limit)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            HealthProblem(rs.getString(4) ?: code, rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(5)),
                        )
                    }
                }
            }
        }

    private fun findings(
        c: java.sql.Connection,
        libraryId: Long,
    ): Pair<Instant?, Map<String, List<String>>> =
        c
            .prepareStatement(
                "SELECT finished_at, ARRAY(SELECT jsonb_array_elements_text(findings -> 'unplaced')), " +
                    "ARRAY(SELECT jsonb_array_elements_text(findings -> 'emptyFolders')) FROM library_scan " +
                    "WHERE library_id = ? AND state = 'done' AND paths IS NULL ORDER BY id DESC LIMIT 1",
            ).use { st ->
                st.setLong(1, libraryId)
                st.executeQuery().use { rs ->
                    if (!rs.next()) return null to emptyMap()

                    fun list(i: Int) = (rs.getArray(i)?.array as Array<*>?)?.map { it.toString() }.orEmpty()
                    rs.getTimestamp(1)?.toInstant() to mapOf("unplaced-file" to list(2), "empty-folder" to list(3))
                }
            }

    private companion object {
        const val DEFAULT_LIMIT = 200
        const val ISSUES = "issues"
        const val TOP = "i.library_id = ? AND i.parent_id IS NULL"

        /** code → a query returning (id, title, path, code or null, detail); parameter = library */
        val ITEM_CHECKS =
            linkedMapOf(
                "non-canonical" to "SELECT i.id, i.title, i.path, NULL::text, NULL::text FROM item i WHERE $TOP AND NOT i.identified",
                "missing-nfo" to
                    "SELECT i.id, i.title, i.path, NULL::text, NULL::text FROM item i WHERE $TOP AND i.identified " +
                    "AND i.kind IN ('movie', 'series') AND i.metadata_from = 'filename'",
                "missing-poster" to
                    "SELECT i.id, i.title, i.path, NULL::text, NULL::text FROM item i WHERE $TOP AND i.kind IN ('movie', 'series') " +
                    "AND NOT EXISTS (SELECT 1 FROM item_image im WHERE im.item_id = i.id AND im.kind = 'poster')",
                "probe-failed" to
                    "SELECT i.id, i.title, f.path, NULL::text, f.probe_error FROM media_file f JOIN item i ON i.id = f.item_id " +
                    "WHERE i.library_id = ? AND f.probe_error IS NOT NULL",
                ISSUES to
                    "SELECT i.id, i.title, i.path, ii.code, ii.detail FROM item_issue ii JOIN item i ON i.id = ii.item_id " +
                    "WHERE i.library_id = ?",
            )
    }
}
