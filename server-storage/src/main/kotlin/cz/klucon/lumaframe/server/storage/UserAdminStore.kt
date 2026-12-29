/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.domain.User
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import javax.sql.DataSource

/** An account for the overview in the admin. */
data class UserSummary(
    val user: User,
    val createdAt: Instant,
    val lastLoginAt: Instant?,
)

/** A sign-in (session) for the Devices page; [id] is a shortened token hash, the token itself is never handed out. */
data class SessionSummary(
    val id: String,
    val username: String,
    val displayName: String,
    val ip: String?,
    val userAgent: String?,
    val createdAt: Instant,
    val lastSeenAt: Instant,
)

/** A sign-in attempt record. */
data class LoginRecord(
    val username: String,
    val ip: String,
    val success: Boolean,
    val at: Instant,
)

/** The change would leave no active administrator. */
class LastAdminException : IllegalStateException("At least one active administrator must remain")

/** Account management in the admin. The "at least one active administrator" rule is enforced in a transaction with a lock. */
class UserAdminStore(
    private val dataSource: DataSource,
) {
    companion object {
        /** The session id in the admin = the start of the token hash. */
        const val SESSION_ID_LENGTH = 16
    }

    fun list(): List<UserSummary> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT id, username, display_name, role, disabled, created_at, last_login_at " +
                        "FROM user_account ORDER BY lower(username)",
                ).use { st ->
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    UserSummary(
                                        User(rs.getLong(1), rs.getString(2), rs.getString(3), Role.of(rs.getString(4)), rs.getBoolean(5)),
                                        rs.getTimestamp(6).toInstant(),
                                        rs.getTimestamp(7)?.toInstant(),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    /** Changes the display name, role and disabling; returns null if the account does not exist. */
    fun update(
        id: Long,
        displayName: String?,
        role: Role?,
        disabled: Boolean?,
    ): User? =
        guardedAdmins { c ->
            c
                .prepareStatement(
                    "UPDATE user_account SET display_name = COALESCE(?, display_name), role = COALESCE(?, role), " +
                        "disabled = COALESCE(?, disabled) WHERE id = ? RETURNING id, username, display_name, role, disabled",
                ).use { st ->
                    st.setString(1, displayName)
                    st.setString(2, role?.code)
                    if (disabled == null) st.setNull(3, java.sql.Types.BOOLEAN) else st.setBoolean(3, disabled)
                    st.setLong(4, id)
                    st.executeQuery().use { rs ->
                        if (rs.next()) {
                            User(
                                rs.getLong(1),
                                rs.getString(2),
                                rs.getString(3),
                                Role.of(rs.getString(4)),
                                rs.getBoolean(5),
                            )
                        } else {
                            null
                        }
                    }
                }
        }

    fun delete(id: Long): Boolean =
        guardedAdmins { c ->
            c.prepareStatement("DELETE FROM user_account WHERE id = ?").use { st ->
                st.setLong(1, id)
                st.executeUpdate() > 0
            }
        }

    fun setPasswordHash(
        id: Long,
        hash: String,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE user_account SET password_hash = ? WHERE id = ?").use { st ->
                st.setString(1, hash)
                st.setLong(2, id)
                st.executeUpdate() > 0
            }
        }

    fun passwordHash(id: Long): String? =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT password_hash FROM user_account WHERE id = ?").use { st ->
                st.setLong(1, id)
                st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    /** Ends the account's sessions (after a new password or disabling); [keepTokenHash] keeps the current session. */
    fun deleteSessions(
        userId: Long,
        keepTokenHash: String? = null,
    ): Int =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM user_session WHERE user_id = ? AND token_hash IS DISTINCT FROM ?").use { st ->
                st.setLong(1, userId)
                st.setString(2, keepTokenHash)
                st.executeUpdate()
            }
        }

    fun sessions(): List<SessionSummary> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT left(s.token_hash, $SESSION_ID_LENGTH), u.username, u.display_name, s.ip, s.user_agent, " +
                        "s.created_at, s.last_seen_at FROM user_session s JOIN user_account u ON u.id = s.user_id " +
                        "WHERE s.expires_at > now() ORDER BY s.last_seen_at DESC",
                ).use { st ->
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    SessionSummary(
                                        rs.getString(1),
                                        rs.getString(2),
                                        rs.getString(3),
                                        rs.getString(4),
                                        rs.getString(5),
                                        rs.getTimestamp(6).toInstant(),
                                        rs.getTimestamp(7).toInstant(),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    /** Revokes a sign-in by the shortened hash; revokes only on an unambiguous match. */
    fun revokeSession(id: String): Boolean {
        if (!Regex("^[0-9a-f]{$SESSION_ID_LENGTH}$").matches(id)) return false
        return dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "DELETE FROM user_session WHERE left(token_hash, $SESSION_ID_LENGTH) = ? " +
                        "AND (SELECT count(*) FROM user_session WHERE left(token_hash, $SESSION_ID_LENGTH) = ?) = 1",
                ).use { st ->
                    st.setString(1, id)
                    st.setString(2, id)
                    st.executeUpdate() > 0
                }
        }
    }

    /** Recent sign-in attempts (without internal setup code records). */
    fun loginHistory(limit: Int): List<LoginRecord> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT username, ip, success, created_at FROM login_attempt WHERE username NOT LIKE '#%' ORDER BY id DESC LIMIT ?",
                ).use { st ->
                    st.setInt(1, limit)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    LoginRecord(rs.getString(1), rs.getString(2), rs.getBoolean(3), rs.getTimestamp(4).toInstant()),
                                )
                            }
                        }
                    }
                }
        }

    fun counts(): Map<String, Long> =
        dataSource.connection.use { c ->
            c.createStatement().use { st ->
                st
                    .executeQuery(
                        "SELECT (SELECT count(*) FROM user_account), (SELECT count(*) FROM library), " +
                            "(SELECT count(*) FROM user_session WHERE expires_at > now())",
                    ).use { rs ->
                        rs.next()
                        mapOf("users" to rs.getLong(1), "libraries" to rs.getLong(2), "sessions" to rs.getLong(3))
                    }
            }
        }

    /**
     * Runs a change in a transaction with the accounts lock and checks that at least one active administrator remains after it.
     * Otherwise rolls the change back and throws [LastAdminException].
     */
    private fun <T> guardedAdmins(block: (Connection) -> T): T =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                c.createStatement().use { it.execute("LOCK TABLE user_account IN EXCLUSIVE MODE") }
                val result = block(c)
                val admins =
                    c.createStatement().use { st ->
                        st.executeQuery("SELECT count(*) FROM user_account WHERE role = 'admin' AND NOT disabled").use {
                            it.next()
                            it.getLong(1)
                        }
                    }
                if (admins == 0L) throw LastAdminException()
                c.commit()
                result
            } catch (e: SQLException) {
                c.rollback()
                throw e
            } catch (e: LastAdminException) {
                c.rollback()
                throw e
            }
        }
}
