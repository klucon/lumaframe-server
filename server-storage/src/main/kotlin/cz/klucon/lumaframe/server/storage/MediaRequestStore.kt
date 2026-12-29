/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.ResultSet
import java.time.Instant
import javax.sql.DataSource

/** A request for a film or series. */
data class MediaRequest(
    val id: Long,
    val userId: Long,
    val userName: String,
    val kind: String,
    val title: String,
    val year: Int?,
    val tmdbId: String?,
    val note: String?,
    val status: String,
    val answer: String?,
    val itemId: Long?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** What a member asks for. */
data class NewMediaRequest(
    val kind: String,
    val title: String,
    val year: Int?,
    val tmdbId: String?,
    val note: String?,
)

/** Requests of household members: own ones for a user, all for the administrator. */
class MediaRequestStore(
    private val dataSource: DataSource,
) {
    /** Own requests of the user (all profiles), or all requests (userId = null), newest first. */
    fun list(userId: Long?): List<MediaRequest> =
        dataSource.connection.use { c ->
            val sql = "$SELECT WHERE (?::bigint IS NULL OR r.user_id = ?) ORDER BY r.created_at DESC, r.id DESC LIMIT $MAX_LIST"
            c.prepareStatement(sql).use { st ->
                st.setObject(1, userId, java.sql.Types.BIGINT)
                st.setObject(2, userId, java.sql.Types.BIGINT)
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.request()) } }
            }
        }

    fun get(id: Long): MediaRequest? =
        dataSource.connection.use { c ->
            c.prepareStatement("$SELECT WHERE r.id = ?").use { st ->
                st.setLong(1, id)
                st.executeQuery().use { rs -> if (rs.next()) rs.request() else null }
            }
        }

    /** A new request; null = the user already has [MAX_OPEN] open requests. */
    fun add(
        userId: Long,
        profileId: Long?,
        request: NewMediaRequest,
    ): Long? =
        dataSource.connection.use { c ->
            val open =
                c.prepareStatement("SELECT count(*) FROM media_request WHERE user_id = ? AND status = 'open'").use { st ->
                    st.setLong(1, userId)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                }
            if (open >= MAX_OPEN) return null
            c
                .prepareStatement(
                    "INSERT INTO media_request (user_id, profile_id, kind, title, year, tmdb_id, note) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id",
                ).use { st ->
                    st.setLong(1, userId)
                    st.setObject(2, profileId, java.sql.Types.BIGINT)
                    st.setString(3, request.kind)
                    st.setString(4, request.title)
                    st.setObject(5, request.year, java.sql.Types.INTEGER)
                    st.setString(6, request.tmdbId)
                    st.setString(7, request.note)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
                }
        }

    /** The user withdraws an own open request. */
    fun withdraw(
        userId: Long,
        id: Long,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM media_request WHERE id = ? AND user_id = ? AND status = 'open'").use { st ->
                st.setLong(1, id)
                st.setLong(2, userId)
                st.executeUpdate() == 1
            }
        }

    /** The administrator answers: approved, rejected, done (or back to open). */
    fun answer(
        id: Long,
        status: String,
        answer: String?,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE media_request SET status = ?, answer = ?, updated_at = now() WHERE id = ?").use { st ->
                st.setString(1, status)
                st.setString(2, answer)
                st.setLong(3, id)
                st.executeUpdate() == 1
            }
        }

    /**
     * Open and approved requests whose title appeared in the library (exact TMDB ID of the same kind) become done.
     * Returns the fulfilled requests.
     */
    fun fulfil(): List<MediaRequest> =
        dataSource
            .inTransaction { c ->
                val ids =
                    c
                        .prepareStatement(
                            "UPDATE media_request r SET status = 'done', item_id = x.item_id, updated_at = now() " +
                                "FROM (SELECT DISTINCT ON (r2.id) r2.id, e.item_id FROM media_request r2 " +
                                "JOIN external_id e ON e.provider = 'tmdb' AND e.value = r2.tmdb_id " +
                                "JOIN item i ON i.id = e.item_id AND i.kind = r2.kind " +
                                "WHERE r2.status IN ('open', 'approved') AND r2.tmdb_id IS NOT NULL ORDER BY r2.id, e.item_id) x " +
                                "WHERE r.id = x.id RETURNING r.id",
                        ).use { st -> st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } } }
                ids
            }.mapNotNull(::get)

    private fun ResultSet.request() =
        MediaRequest(
            id = getLong("id"),
            userId = getLong("user_id"),
            userName = getString("display_name"),
            kind = getString("kind"),
            title = getString("title"),
            year = getObject("year") as Int?,
            tmdbId = getString("tmdb_id"),
            note = getString("note"),
            status = getString("status"),
            answer = getString("answer"),
            itemId = getObject("item_id") as Long?,
            createdAt = getTimestamp("created_at").toInstant(),
            updatedAt = getTimestamp("updated_at").toInstant(),
        )

    companion object {
        const val MAX_OPEN = 20
        private const val MAX_LIST = 500
        private const val SELECT =
            "SELECT r.id, r.user_id, u.display_name, r.kind, r.title, r.year, r.tmdb_id, r.note, r.status, r.answer, r.item_id, " +
                "r.created_at, r.updated_at FROM media_request r JOIN user_account u ON u.id = r.user_id"
    }
}
