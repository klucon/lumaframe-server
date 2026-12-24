/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import javax.sql.DataSource

/** One rename (file or folder) in a plan. */
data class RenameOp(
    val n: Int,
    val itemId: Long?,
    val title: String,
    /** file | folder */
    val kind: String,
    val source: String,
    val target: String,
    /** Why: movie-template, sidecar, season-folder … */
    val reason: String?,
    /** File size and modification time at planning – a changed file is not renamed. */
    val size: Long? = null,
    val modified: Instant? = null,
    /** planned | blocked | done | skipped | failed | undone */
    val status: String = "planned",
    val message: String? = null,
    /** Folders the step created (from the top). */
    val createdDirs: List<String> = emptyList(),
)

/** A rename plan and its state. */
data class RenamePlan(
    val id: Long,
    val libraryId: Long,
    /** planned | applied | partial | undone | discarded */
    val status: String,
    val createdAt: Instant,
    val appliedAt: Instant?,
    val undoneAt: Instant?,
    val counts: Map<String, Int>,
)

/** A title file for the name template. */
data class RenameFile(
    val path: String,
    val version: String?,
    val part: Int,
    /** Picture width from the analysis (for the resolution tag), null = unknown. */
    val width: Int?,
    val size: Long,
    val modified: Instant,
)

/** A series episode for the template. */
data class RenameEpisode(
    val season: Int,
    val episode: Int,
    val episodeEnd: Int?,
    val title: String,
    val files: List<RenameFile>,
    /** Where the title comes from: user | nfo | filename | provider (TMDB episode titles may not match the numbering). */
    val titleSource: String? = null,
    /** Season and episode come from a manual assignment, not from the file. */
    val mapped: Boolean = false,
)

/** A library movie or series with a TMDB ID. */
data class RenameTitle(
    val itemId: Long,
    /** movie | series */
    val kind: String,
    val title: String,
    val year: Int?,
    val path: String,
    val tmdb: String,
    val files: List<RenameFile>,
    val episodes: List<RenameEpisode>,
)

/** Rename plans and their inputs. */
class RenamePlanStore(
    private val dataSource: DataSource,
) {
    /** Changes the state of the operations of titles [itemIds] in a plan from [from] to [to]. */
    fun setOpStatus(
        planId: Long,
        itemIds: Collection<Long>?,
        from: String,
        to: String,
    ) = dataSource.connection.use { c ->
        c
            .prepareStatement(
                "UPDATE rename_op SET status = ? WHERE plan_id = ? AND status = ? AND (?::bigint[] IS NULL OR item_id = ANY (?))",
            ).use { st ->
                val ids = itemIds?.let { c.createArrayOf("bigint", it.toTypedArray()) }
                st.setString(1, to)
                st.setLong(2, planId)
                st.setString(C3, from)
                st.setArray(C4, ids)
                st.setArray(C5, ids)
                st.executeUpdate()
            }
    }

    /** Library folders (roots – these are never renamed). */
    fun libraryFolders(libraryId: Long): List<String> =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT path FROM library_folder WHERE library_id = ? AND NOT inbox ORDER BY path").use { st ->
                st.setLong(1, libraryId)
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
        }

    /** The library's "inbox" folder; null = the library has none. */
    fun libraryInbox(libraryId: Long): String? =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT path FROM library_folder WHERE library_id = ? AND inbox").use { st ->
                st.setLong(1, libraryId)
                st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    /** Library movies and series with a TMDB ID, their files and episodes. */
    fun titles(libraryId: Long): List<RenameTitle> =
        dataSource.connection.use { c ->
            val files = files(c, libraryId)
            val episodes = episodes(c, libraryId, files)
            c
                .prepareStatement(
                    "SELECT i.id, i.kind, i.title, i.year, i.path, e.value FROM item i " +
                        "JOIN external_id e ON e.item_id = i.id AND e.provider = 'tmdb' " +
                        "WHERE i.library_id = ? AND i.kind IN ('movie', 'series') ORDER BY i.sort_title",
                ).use { st ->
                    st.setLong(1, libraryId)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                val id = rs.getLong(1)
                                add(
                                    RenameTitle(
                                        id,
                                        rs.getString(2),
                                        rs.getString(C3),
                                        rs.getInt(C4).takeUnless { rs.wasNull() },
                                        rs.getString(C5),
                                        rs.getString(C6),
                                        files[id].orEmpty(),
                                        episodes[id].orEmpty(),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    private fun files(
        c: java.sql.Connection,
        libraryId: Long,
    ): Map<Long, List<RenameFile>> =
        c
            .prepareStatement(
                "SELECT f.item_id, f.path, f.version, f.part, (f.media_info -> 'video' ->> 'width')::int, f.size_bytes, f.modified_at " +
                    "FROM media_file f JOIN item i ON i.id = f.item_id WHERE i.library_id = ? ORDER BY f.part, f.path",
            ).use { st ->
                st.setLong(1, libraryId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                rs.getLong(1) to
                                    RenameFile(
                                        rs.getString(2),
                                        rs.getString(C3),
                                        rs.getInt(C4),
                                        rs.getInt(C5).takeUnless { rs.wasNull() },
                                        rs.getLong(C6),
                                        rs.getTimestamp(C7).toInstant(),
                                    ),
                            )
                        }
                    }.groupBy({ it.first }, { it.second })
                }
            }

    /** Series episodes (series → season → episode) by series id. */
    private fun episodes(
        c: java.sql.Connection,
        libraryId: Long,
        files: Map<Long, List<RenameFile>>,
    ): Map<Long, List<RenameEpisode>> =
        c
            .prepareStatement(
                "SELECT s.parent_id, e.id, COALESCE(em.season, e.season_number), COALESCE(em.episode, e.episode_number), " +
                    "CASE WHEN em.item_id IS NULL THEN e.episode_end ELSE em.episode_end END, e.title, " +
                    "(SELECT f.source FROM item_field f WHERE f.item_id = e.id AND f.field = 'title'), em.item_id IS NOT NULL " +
                    "FROM item e JOIN item s ON s.id = e.parent_id LEFT JOIN episode_mapping em ON em.item_id = e.id " +
                    "WHERE e.library_id = ? AND e.kind = 'episode' AND COALESCE(em.season, e.season_number) IS NOT NULL " +
                    "AND COALESCE(em.episode, e.episode_number) IS NOT NULL ORDER BY 3, 4",
            ).use { st ->
                st.setLong(1, libraryId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val series = rs.getLong(1)
                            val episode = rs.getLong(2)
                            add(
                                series to
                                    RenameEpisode(
                                        rs.getInt(C3),
                                        rs.getInt(C4),
                                        rs.getInt(C5).takeUnless { rs.wasNull() },
                                        rs.getString(C6),
                                        files[episode].orEmpty(),
                                        rs.getString(C7),
                                        rs.getBoolean(C8),
                                    ),
                            )
                        }
                    }.groupBy({ it.first }, { it.second })
                }
            }

    fun create(
        libraryId: Long,
        ops: List<RenameOp>,
        auto: Boolean = false,
    ): Long =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                val id =
                    c.prepareStatement("INSERT INTO rename_plan (library_id, auto) VALUES (?, ?) RETURNING id").use { st ->
                        st.setLong(1, libraryId)
                        st.setBoolean(2, auto)
                        st.executeQuery().use { rs ->
                            rs.next()
                            rs.getLong(1)
                        }
                    }
                c
                    .prepareStatement(
                        "INSERT INTO rename_op (plan_id, n, item_id, title, kind, source, target, reason, size_bytes, modified_at, " +
                            "status, message) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    ).use { st ->
                        for (op in ops) {
                            var i = 0
                            st.setLong(++i, id)
                            st.setInt(++i, op.n)
                            st.setObject(++i, op.itemId)
                            st.setString(++i, op.title)
                            st.setString(++i, op.kind)
                            st.setString(++i, op.source)
                            st.setString(++i, op.target)
                            st.setString(++i, op.reason)
                            st.setObject(++i, op.size)
                            st.setTimestamp(++i, op.modified?.let(Timestamp::from))
                            st.setString(++i, op.status)
                            st.setString(++i, op.message)
                            st.addBatch()
                        }
                        st.executeBatch()
                    }
                c.commit()
                id
            } catch (e: java.sql.SQLException) {
                c.rollback()
                throw e
            } finally {
                // Roll back an uncommitted change (any exception) before switching autoCommit would commit it.
                c.rollback()
                c.autoCommit = true
            }
        }

    fun plans(limit: Int): List<RenamePlan> =
        dataSource.connection.use { c ->
            c.prepareStatement("$PLAN GROUP BY p.id ORDER BY p.created_at DESC LIMIT ?").use { st ->
                st.setInt(1, limit)
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toPlan()) } }
            }
        }

    fun plan(id: Long): RenamePlan? =
        dataSource.connection.use { c ->
            c.prepareStatement("$PLAN WHERE p.id = ? GROUP BY p.id").use { st ->
                st.setLong(1, id)
                st.executeQuery().use { rs -> if (rs.next()) rs.toPlan() else null }
            }
        }

    fun ops(planId: Long): List<RenameOp> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT n, item_id, title, kind, source, target, reason, size_bytes, modified_at, status, message, created_dirs " +
                        "FROM rename_op WHERE plan_id = ? ORDER BY n",
                ).use { st ->
                    st.setLong(1, planId)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toOp()) } }
                }
        }

    /** An operation result – written right after each step (the log survives a server crash). */
    fun opResult(
        planId: Long,
        n: Int,
        status: String,
        message: String?,
        createdDirs: List<String> = emptyList(),
    ) = dataSource.connection.use { c ->
        c.prepareStatement("UPDATE rename_op SET status = ?, message = ?, created_dirs = ? WHERE plan_id = ? AND n = ?").use { st ->
            st.setString(1, status)
            st.setString(2, message)
            st.setArray(C3, c.createArrayOf("text", createdDirs.toTypedArray()))
            st.setLong(C4, planId)
            st.setInt(C5, n)
            st.executeUpdate()
        }
    }

    /** The plan state; applied/partial set the apply time, undone the undo time. */
    fun setStatus(
        planId: Long,
        status: String,
    ) = dataSource.connection.use { c ->
        val time =
            when (status) {
                "applied", "partial" -> ", applied_at = now()"
                "undone" -> ", undone_at = now()"
                else -> ""
            }
        c.prepareStatement("UPDATE rename_plan SET status = ?$time WHERE id = ?").use { st ->
            st.setString(1, status)
            st.setLong(2, planId)
            st.executeUpdate()
        }
    }

    /** Proposals from the Media check. */
    val proposals = ProposalStore(dataSource)

    private fun ResultSet.toPlan(): RenamePlan {
        val counts =
            (getArray("states")?.array as? Array<*>)
                .orEmpty()
                .filterIsInstance<String>()
                .groupingBy { it }
                .eachCount()
        return RenamePlan(
            getLong("id"),
            getLong("library_id"),
            getString("status"),
            getTimestamp("created_at").toInstant(),
            getTimestamp("applied_at")?.toInstant(),
            getTimestamp("undone_at")?.toInstant(),
            counts,
        )
    }

    private companion object {
        const val C3 = 3
        const val C4 = 4
        const val C5 = 5
        const val C6 = 6
        const val C7 = 7
        const val C8 = 8
        const val PLAN =
            "SELECT p.id, p.library_id, p.status, p.created_at, p.applied_at, p.undone_at, " +
                "array_remove(array_agg(o.status), NULL) AS states FROM rename_plan p LEFT JOIN rename_op o ON o.plan_id = p.id"
    }
}

internal fun ResultSet.toOp() =
    RenameOp(
        getInt("n"),
        getLong("item_id").takeUnless { wasNull() },
        getString("title"),
        getString("kind"),
        getString("source"),
        getString("target"),
        getString("reason"),
        getLong("size_bytes").takeUnless { wasNull() },
        getTimestamp("modified_at")?.toInstant(),
        getString("status"),
        getString("message"),
        (getArray("created_dirs")?.array as? Array<*>).orEmpty().filterIsInstance<String>(),
    )
