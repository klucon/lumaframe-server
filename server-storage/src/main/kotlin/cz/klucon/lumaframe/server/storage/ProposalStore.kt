/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.Instant
import javax.sql.DataSource

/** A write proposal (NFO, image) with the title it belongs to. */
data class WriteProposal(
    val planId: Long,
    val libraryId: Long,
    val n: Int,
    val itemId: Long,
    /** nfo | image */
    val kind: String,
    /** create | update */
    val action: String,
    val path: String,
    val changes: String?,
    val status: String,
    val message: String?,
    val rootId: Long,
    val rootTitle: String,
)

/** Proposals from the Media check: automatic plans, their operations and title rejections. */
class ProposalStore(
    private val dataSource: DataSource,
) {
    /** Libraries the Media check walks (movies, series, mixed). */
    fun checkedLibraries(): List<Long> =
        dataSource.connection.use { c ->
            c.createStatement().use { st ->
                st
                    .executeQuery("SELECT id FROM library WHERE type IN ('movies', 'shows', 'mixed') ORDER BY id")
                    .use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
            }
        }

    /** Automatic plans of the library, newest first. */
    fun autoPlans(libraryId: Long): List<Long> =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT id FROM rename_plan WHERE library_id = ? AND auto ORDER BY id DESC").use { st ->
                st.setLong(1, libraryId)
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
            }
        }

    /** Operations of automatic plans in the states [statuses] (proposals, applied, rejected) – (plan, library, operation). */
    fun proposalOps(
        libraryId: Long?,
        statuses: Collection<String>,
    ): List<Triple<Long, Long, RenameOp>> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT p.id AS plan_id, p.library_id, o.n, o.item_id, o.title, o.kind, o.source, o.target, o.reason, o.size_bytes, " +
                        "o.modified_at, o.status, o.message, o.created_dirs FROM rename_op o JOIN rename_plan p ON p.id = o.plan_id " +
                        "WHERE p.auto AND (?::bigint IS NULL OR p.library_id = ?) AND o.status = ANY (?) ORDER BY o.title, p.id, o.n",
                ).use { st ->
                    st.setObject(1, libraryId)
                    st.setObject(2, libraryId)
                    st.setArray(THIRD, c.createArrayOf("text", statuses.toTypedArray()))
                    st.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(Triple(rs.getLong("plan_id"), rs.getLong("library_id"), rs.toOp())) }
                    }
                }
        }

    /** Time of the last Media check (creation of the last automatic plan), null = not run yet. */
    fun lastCheck(): Instant? =
        dataSource.connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT max(created_at) FROM rename_plan WHERE auto").use { rs ->
                    if (rs.next()) rs.getTimestamp(1)?.toInstant() else null
                }
            }
        }

    fun rejections(): Map<Long, String> =
        dataSource.connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT item_id, fingerprint FROM rename_rejection").use { rs ->
                    buildMap { while (rs.next()) put(rs.getLong(1), rs.getString(2)) }
                }
            }
        }

    /** Remembers a title rejection with the proposal fingerprint; a null fingerprint removes the rejection (offer again). */
    fun setRejection(
        itemId: Long,
        fingerprint: String?,
    ) = dataSource.connection.use { c ->
        val sql =
            if (fingerprint == null) {
                "DELETE FROM rename_rejection WHERE item_id = ?"
            } else {
                "INSERT INTO rename_rejection (item_id, fingerprint) VALUES (?, ?) " +
                    "ON CONFLICT (item_id) DO UPDATE SET fingerprint = excluded.fingerprint, rejected_at = now()"
            }
        c.prepareStatement(sql).use { st ->
            st.setLong(1, itemId)
            if (fingerprint != null) st.setString(2, fingerprint)
            st.executeUpdate()
        }
    }

    /** Automatic plans for writing the library's NFO and images, newest first. */
    fun autoWritePlans(libraryId: Long): List<Long> =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT id FROM write_plan WHERE library_id = ? AND auto ORDER BY id DESC").use { st ->
                st.setLong(1, libraryId)
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
            }
        }

    /** Changes write operations from the state [from] to [to]: operations [ids] by number ([byOp]), or items; null = all. */
    fun setWriteOpStatus(
        planId: Long,
        ids: Collection<Number>?,
        from: String,
        to: String,
        byOp: Boolean = false,
    ) = dataSource.connection.use { c ->
        val column = if (byOp) "n" else "item_id"
        c
            .prepareStatement(
                "UPDATE write_op SET status = ? WHERE plan_id = ? AND status = ? AND (?::bigint[] IS NULL OR $column = ANY (?))",
            ).use { st ->
                val ids = ids?.let { c.createArrayOf("bigint", it.map(Number::toLong).toTypedArray()) }
                st.setString(1, to)
                st.setLong(2, planId)
                st.setString(THIRD, from)
                st.setArray(FOURTH, ids)
                st.setArray(FIFTH, ids)
                st.executeUpdate()
            }
    }

    /** The write plan state by its operations (applied / partial / undone / planned). */
    fun setWriteStatus(
        planId: Long,
        status: String,
    ) = dataSource.connection.use { c ->
        c.prepareStatement("UPDATE write_plan SET status = ? WHERE id = ?").use { st ->
            st.setString(1, status)
            st.setLong(2, planId)
            st.executeUpdate()
        }
    }

    /** Rejected parts of proposals: (title, part nfo|poster|fanart|logo) → fingerprint. */
    fun writeRejections(): Map<Pair<Long, String>, String> =
        dataSource.connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT item_id, part, fingerprint FROM write_rejection").use { rs ->
                    buildMap { while (rs.next()) put(rs.getLong(1) to rs.getString(2), rs.getString(THIRD)) }
                }
            }
        }

    /** Remembers a rejection of a title's NFO/image proposal; a null fingerprint removes it (offer again). */
    fun setWriteRejection(
        itemId: Long,
        part: String,
        fingerprint: String?,
    ) = dataSource.connection.use { c ->
        val sql =
            if (fingerprint == null) {
                "DELETE FROM write_rejection WHERE item_id = ? AND part = ?"
            } else {
                "INSERT INTO write_rejection (item_id, part, fingerprint) VALUES (?, ?, ?) " +
                    "ON CONFLICT (item_id, part) DO UPDATE SET fingerprint = excluded.fingerprint, rejected_at = now()"
            }
        c.prepareStatement(sql).use { st ->
            st.setLong(1, itemId)
            st.setString(2, part)
            if (fingerprint != null) st.setString(THIRD, fingerprint)
            st.executeUpdate()
        }
    }

    /** The item's title (movie, series): for an episode its series, otherwise the item itself. */
    fun roots(itemIds: Collection<Long>): Map<Long, Long> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT i.id, CASE WHEN i.kind = 'episode' THEN $SERIES_OF_EPISODE " +
                        "WHEN i.kind = 'season' THEN COALESCE(i.parent_id, i.id) ELSE i.id END FROM item i WHERE i.id = ANY (?)",
                ).use { st ->
                    st.setArray(1, c.createArrayOf("bigint", itemIds.toTypedArray()))
                    st.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getLong(1), rs.getLong(2)) } }
                }
        }

    /** Operations of automatic write plans in the states [statuses] with the title (the series for an episode). */
    fun writeOps(
        libraryId: Long?,
        statuses: Collection<String>,
    ): List<WriteProposal> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT p.id, p.library_id, o.n, o.item_id, o.kind, o.action, o.path, o.changes, o.status, o.message, " +
                        "r.id, r.title FROM write_op o JOIN write_plan p ON p.id = o.plan_id JOIN item i ON i.id = o.item_id " +
                        "JOIN item r ON r.id = CASE WHEN i.kind = 'episode' THEN $SERIES_OF_EPISODE ELSE i.id END " +
                        "WHERE p.auto AND (?::bigint IS NULL OR p.library_id = ?) AND o.status = ANY (?) ORDER BY r.sort_title, p.id, o.n",
                ).use { st ->
                    st.setObject(1, libraryId)
                    st.setObject(2, libraryId)
                    st.setArray(THIRD, c.createArrayOf("text", statuses.toTypedArray()))
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                var k = 0
                                add(
                                    WriteProposal(
                                        rs.getLong(++k),
                                        rs.getLong(++k),
                                        rs.getInt(++k),
                                        rs.getLong(++k),
                                        rs.getString(++k),
                                        rs.getString(++k),
                                        rs.getString(++k),
                                        rs.getString(++k),
                                        rs.getString(++k),
                                        rs.getString(++k),
                                        rs.getLong(++k),
                                        rs.getString(++k),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    private companion object {
        const val THIRD = 3

        /** The episode's series (episode → season → series), otherwise the episode itself. */
        const val SERIES_OF_EPISODE = "COALESCE((SELECT s.parent_id FROM item s WHERE s.id = i.parent_id), i.id)"
        const val FOURTH = 4
        const val FIFTH = 5
    }
}
