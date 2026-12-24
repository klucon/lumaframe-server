/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.Instant
import javax.sql.DataSource

/** A write plan operation: one file (NFO or image). */
data class WriteOp(
    val n: Int,
    val itemId: Long?,
    val title: String,
    /** nfo | image */
    val kind: String,
    /** create | update */
    val action: String,
    val path: String,
    /** Changed fields (comma-separated) or the image kind. */
    val changes: String?,
    val content: String? = null,
    val source: String? = null,
    val beforeSha: String? = null,
    val afterSha: String? = null,
    val backup: String? = null,
    /** planned | done | skipped | failed | undone */
    val status: String = "planned",
    val message: String? = null,
)

/** A write plan and its state. */
data class WritePlan(
    val id: Long,
    val libraryId: Long,
    /** planned | applied | undone | discarded */
    val status: String,
    val options: String,
    val createdAt: Instant,
    val appliedAt: Instant?,
    val undoneAt: Instant?,
    val counts: Map<String, Int>,
)

/** A library item for a write plan: files, images in the folder and images from add-ons. */
data class WriteTarget(
    val itemId: Long,
    /** movie | series | episode */
    val kind: String,
    val path: String,
    /** Video files (for a movie the versions and parts in order). */
    val files: List<String>,
    /** Image kinds in the folder (poster, fanart, logo, landscape …). */
    val localImages: Set<String>,
    /** Add-on images in the cache: kind → path. */
    val remote: Map<String, String>,
)

/** Plans for writing NFO files and images. */
class WritePlanStore(
    private val dataSource: DataSource,
) {
    fun create(
        libraryId: Long,
        options: String,
        ops: List<WriteOp>,
        auto: Boolean = false,
    ): Long =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                val id =
                    c
                        .prepareStatement(
                            "INSERT INTO write_plan (library_id, status, options, auto) VALUES (?, 'planned', ?::jsonb, ?) RETURNING id",
                        ).use { st ->
                            st.setLong(1, libraryId)
                            st.setString(2, options)
                            st.setBoolean(3, auto)
                            st.executeQuery().use { rs ->
                                rs.next()
                                rs.getLong(1)
                            }
                        }
                c
                    .prepareStatement(
                        "INSERT INTO write_op (plan_id, n, item_id, title, kind, action, path, changes, content, source, before_sha) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    ).use { st ->
                        for (op in ops) {
                            var i = 0
                            st.setLong(++i, id)
                            st.setInt(++i, op.n)
                            st.setObject(++i, op.itemId)
                            st.setString(++i, op.title)
                            st.setString(++i, op.kind)
                            st.setString(++i, op.action)
                            st.setString(++i, op.path)
                            st.setString(++i, op.changes)
                            st.setString(++i, op.content)
                            st.setString(++i, op.source)
                            st.setString(++i, op.beforeSha)
                            st.addBatch()
                        }
                        st.executeBatch()
                    }
                c.commit()
                id
            } catch (e: java.sql.SQLException) {
                c.rollback()
                throw e
            }
        }

    fun plans(
        libraryId: Long?,
        limit: Int,
    ): List<WritePlan> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "$PLAN WHERE (?::bigint IS NULL OR p.library_id = ?) GROUP BY p.id ORDER BY p.created_at DESC LIMIT ?",
                ).use { st ->
                    st.setObject(1, libraryId)
                    st.setObject(2, libraryId)
                    st.setInt(3, limit)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toPlan()) } }
                }
        }

    fun plan(id: Long): WritePlan? =
        dataSource.connection.use { c ->
            c.prepareStatement("$PLAN WHERE p.id = ? GROUP BY p.id").use { st ->
                st.setLong(1, id)
                st.executeQuery().use { rs -> if (rs.next()) rs.toPlan() else null }
            }
        }

    /** Plan operations; [withContent] = including the NFO content (for applying and the preview). */
    fun ops(
        planId: Long,
        withContent: Boolean = false,
    ): List<WriteOp> =
        dataSource.connection.use { c ->
            val content = if (withContent) "content" else "NULL AS content"
            c
                .prepareStatement(
                    "SELECT n, item_id, title, kind, action, path, changes, $content, source, before_sha, after_sha, backup, " +
                        "status, message " +
                        "FROM write_op WHERE plan_id = ? ORDER BY n",
                ).use { st ->
                    st.setLong(1, planId)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    WriteOp(
                                        rs.getInt("n"),
                                        rs.getLong("item_id").takeUnless { rs.wasNull() },
                                        rs.getString("title"),
                                        rs.getString("kind"),
                                        rs.getString("action"),
                                        rs.getString("path"),
                                        rs.getString("changes"),
                                        rs.getString("content"),
                                        rs.getString("source"),
                                        rs.getString("before_sha"),
                                        rs.getString("after_sha"),
                                        rs.getString("backup"),
                                        rs.getString("status"),
                                        rs.getString("message"),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    /** An operation result after applying or undoing. */
    fun opResult(
        planId: Long,
        n: Int,
        status: String,
        message: String?,
        afterSha: String? = null,
        backup: String? = null,
    ) {
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "UPDATE write_op SET status = ?, message = ?, after_sha = COALESCE(?, after_sha), backup = COALESCE(?, backup) " +
                        "WHERE plan_id = ? AND n = ?",
                ).use { st ->
                    st.setString(1, status)
                    st.setString(2, message)
                    st.setString(3, afterSha)
                    st.setString(4, backup)
                    st.setLong(5, planId)
                    st.setInt(6, n)
                    st.executeUpdate()
                }
        }
    }

    /** Changes the plan state only from [from] (a concurrent apply of the same plan does not succeed twice). */
    fun setStatus(
        id: Long,
        from: String,
        to: String,
    ): Boolean =
        dataSource.connection.use { c ->
            val stamp =
                when (to) {
                    "applied" -> ", applied_at = now()"
                    "undone" -> ", undone_at = now()"
                    else -> ""
                }
            c.prepareStatement("UPDATE write_plan SET status = ?$stamp WHERE id = ? AND status = ?").use { st ->
                st.setString(1, to)
                st.setLong(2, id)
                st.setString(3, from)
                st.executeUpdate() > 0
            }
        }

    /** Library movies, series and episodes for a write plan. */
    fun targets(libraryId: Long): List<WriteTarget> =
        dataSource.connection.use { c ->
            c.prepareStatement(TARGETS).use { st ->
                st.setLong(1, libraryId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            @Suppress("UNCHECKED_CAST")
                            fun arr(i: Int) = (rs.getArray(i)?.array as? Array<String?>)?.filterNotNull().orEmpty()
                            val remote =
                                arr(6)
                                    .mapNotNull { r ->
                                        r.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] }
                                    }.toMap()
                            add(WriteTarget(rs.getLong(1), rs.getString(2), rs.getString(3), arr(4), arr(5).toSet(), remote))
                        }
                    }
                }
            }
        }

    private fun java.sql.ResultSet.toPlan(): WritePlan {
        val counts =
            getString(8)
                ?.split(',')
                ?.mapNotNull { p -> p.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1].toInt() } }
                ?.toMap()
                .orEmpty()
        return WritePlan(
            getLong(1),
            getLong(2),
            getString(3),
            getString(4),
            getTimestamp(5).toInstant(),
            getTimestamp(6)?.toInstant(),
            getTimestamp(7)?.toInstant(),
            counts,
        )
    }

    private companion object {
        const val TARGETS =
            "SELECT i.id, i.kind, i.path, " +
                "ARRAY(SELECT f.path FROM media_file f WHERE f.item_id = i.id ORDER BY f.part, f.path), " +
                "ARRAY(SELECT im.kind FROM item_image im WHERE im.item_id = i.id AND im.path NOT LIKE 'embedded:%'), " +
                "ARRAY(SELECT r.kind || '=' || r.path FROM item_remote_image r WHERE r.item_id = i.id AND r.path IS NOT NULL) " +
                "FROM item i WHERE i.library_id = ? AND i.kind IN ('movie', 'series', 'episode') ORDER BY i.kind, i.sort_title, i.id"

        /** A plan and operation counts by "kind-action" and state (for example nfo-update=3, done=3). */
        const val PLAN =
            "SELECT p.id, p.library_id, p.status, p.options::text, p.created_at, p.applied_at, p.undone_at, " +
                "(SELECT string_agg(k || '=' || n, ',') FROM " +
                "(SELECT o.kind || '-' || o.action AS k, count(*) AS n FROM write_op o " +
                "WHERE o.plan_id = p.id GROUP BY 1 UNION ALL SELECT o.status, count(*) FROM write_op o " +
                "WHERE o.plan_id = p.id GROUP BY 1) x) " +
                "FROM write_plan p"
    }
}
