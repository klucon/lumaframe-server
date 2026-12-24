/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.domain.User
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Timestamp
import java.sql.Types
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource

/** The user name already exists (case-insensitive). */
class UsernameTakenException(
    username: String,
) : IllegalArgumentException("User name '$username' already exists")

/** An account including the password hash – only for the sign-in layer. */
data class StoredAccount(
    val user: User,
    val passwordHash: String,
)

/** A valid session with the signed-in user. */
data class StoredSession(
    val user: User,
    val csrfToken: String,
    val expiresAt: Instant,
    val profileId: Long? = null,
    val profileName: String? = null,
    /** The device used to sign in (User-Agent or the app's device name). */
    val device: String? = null,
    /** The IP address at sign-in. */
    val ip: String? = null,
    /** The active profile is a child profile. */
    val child: Boolean = false,
)

/** Accounts, sessions and sign-in attempts in PostgreSQL. */
class AccountStore(
    private val dataSource: DataSource,
) {
    fun createUser(
        username: String,
        displayName: String,
        passwordHash: String,
        role: Role,
    ): User =
        try {
            dataSource.connection.use { c ->
                c
                    .prepareStatement(
                        "INSERT INTO user_account (username, display_name, password_hash, role) VALUES (?, ?, ?, ?) " +
                            "RETURNING id, username, display_name, role, disabled",
                    ).use { st ->
                        st.setString(1, username)
                        st.setString(2, displayName)
                        st.setString(3, passwordHash)
                        st.setString(4, role.code)
                        st.executeQuery().use { rs ->
                            rs.next()
                            rs.toUser()
                        }
                    }
            }
        } catch (e: SQLException) {
            if (e.sqlState == UNIQUE_VIOLATION) throw UsernameTakenException(username) else throw e
        }

    /**
     * Creates the first administrator only if no account exists yet. A table lock in one transaction
     * ensures that not even two concurrent wizards (two browsers) create two first administrators. Otherwise returns null.
     */
    fun createFirstAdmin(
        username: String,
        displayName: String,
        passwordHash: String,
    ): User? =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                c.createStatement().use { it.execute("LOCK TABLE user_account IN EXCLUSIVE MODE") }
                val user = if (isEmpty(c)) insertAdmin(c, username, displayName, passwordHash) else null
                c.commit()
                user
            } catch (e: SQLException) {
                c.rollback()
                throw e
            }
        }

    private fun isEmpty(c: Connection): Boolean =
        c.createStatement().use { st ->
            st.executeQuery("SELECT NOT EXISTS (SELECT 1 FROM user_account)").use { it.next() && it.getBoolean(1) }
        }

    private fun insertAdmin(
        c: Connection,
        username: String,
        displayName: String,
        passwordHash: String,
    ): User =
        c
            .prepareStatement(
                "INSERT INTO user_account (username, display_name, password_hash, role) VALUES (?, ?, ?, 'admin') " +
                    "RETURNING id, username, display_name, role, disabled",
            ).use { st ->
                st.setString(1, username)
                st.setString(2, displayName)
                st.setString(3, passwordHash)
                st.executeQuery().use { rs ->
                    rs.next()
                    rs.toUser()
                }
            }

    fun findByUsername(username: String): StoredAccount? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT id, username, display_name, role, disabled, password_hash FROM user_account WHERE lower(username) = lower(?)",
                ).use { st ->
                    st.setString(1, username)
                    st.executeQuery().use { rs -> if (rs.next()) StoredAccount(rs.toUser(), rs.getString("password_hash")) else null }
                }
        }

    fun countUsers(): Long =
        dataSource.connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT count(*) FROM user_account").use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
        }

    fun markLogin(userId: Long) {
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE user_account SET last_login_at = now() WHERE id = ?").use { st ->
                st.setLong(1, userId)
                st.executeUpdate()
            }
        }
    }

    fun createSession(
        tokenHash: String,
        userId: Long,
        csrfToken: String,
        expiresAt: Instant,
        ip: String?,
        userAgent: String?,
    ) {
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO user_session (token_hash, user_id, csrf_token, expires_at, ip, user_agent) VALUES (?, ?, ?, ?, ?, ?)",
                ).use { st ->
                    st.setString(1, tokenHash)
                    st.setLong(2, userId)
                    st.setString(3, csrfToken)
                    st.setTimestamp(4, Timestamp.from(expiresAt))
                    st.setString(5, ip)
                    st.setString(6, userAgent?.take(MAX_USER_AGENT))
                    st.executeUpdate()
                }
        }
    }

    /**
     * Finds a valid session of an active account and extends it (sliding validity).
     * An expired session and a session of a disabled account are not returned.
     * [device] = the name the device reports now (null = unchanged).
     */
    fun findSession(
        tokenHash: String,
        extendTo: Instant,
        device: String? = null,
    ): StoredSession? =
        dataSource.connection.use { c ->
            // Write to the session at most once a minute (or when the device changes) – not on every request.
            c.prepareStatement(TOUCH_SESSION_SQL).use { st ->
                st.setTimestamp(1, Timestamp.from(extendTo))
                st.setString(2, device?.take(MAX_USER_AGENT))
                st.setString(3, tokenHash)
                st.setString(4, device?.take(MAX_USER_AGENT))
                st.executeUpdate()
            }
            c
                .prepareStatement(
                    """
                    SELECT u.id, u.username, u.display_name, u.role, u.disabled, s.csrf_token, s.expires_at,
                      s.profile_id, (SELECT p.name FROM user_profile p WHERE p.id = s.profile_id) AS profile_name, s.user_agent, s.ip,
                      COALESCE((SELECT p.child FROM user_profile p WHERE p.id = s.profile_id), FALSE) AS child
                    FROM user_session s JOIN user_account u ON u.id = s.user_id
                    WHERE s.token_hash = ? AND s.expires_at > now() AND NOT u.disabled
                    """.trimIndent(),
                ).use { st ->
                    st.setString(1, tokenHash)
                    st.executeQuery().use { rs ->
                        if (rs.next()) {
                            StoredSession(
                                rs.toUser(),
                                rs.getString("csrf_token"),
                                rs.getTimestamp("expires_at").toInstant(),
                                rs.getLong("profile_id").takeUnless { rs.wasNull() },
                                rs.getString("profile_name"),
                                rs.getString("user_agent"),
                                rs.getString("ip"),
                                rs.getBoolean("child"),
                            )
                        } else {
                            null
                        }
                    }
                }
        }

    fun deleteSession(tokenHash: String) {
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM user_session WHERE token_hash = ?").use { st ->
                st.setString(1, tokenHash)
                st.executeUpdate()
            }
        }
    }

    /**
     * Deletes expired sessions, sessions unused for [idleDays] days (null = only expired ones) and old sign-in attempt records.
     * Returns the number of signed-out sessions.
     */
    fun purgeExpired(
        keepAttempts: Duration,
        idleDays: Int? = null,
    ): Int =
        dataSource.connection.use { c ->
            val delete = "DELETE FROM user_session WHERE expires_at <= now() OR last_seen_at < now() - make_interval(days => ?)"
            val sessions =
                c.prepareStatement(delete).use { st ->
                    st.setObject(1, idleDays, Types.INTEGER)
                    st.executeUpdate()
                }
            c.prepareStatement("DELETE FROM login_attempt WHERE created_at < now() - make_interval(secs => ?)").use { st ->
                st.setDouble(1, keepAttempts.seconds.toDouble())
                st.executeUpdate()
            }
            sessions
        }

    fun recordAttempt(
        ip: String,
        username: String,
        success: Boolean,
    ) {
        dataSource.connection.use { c ->
            c.prepareStatement("INSERT INTO login_attempt (ip, username, success) VALUES (?, ?, ?)").use { st ->
                st.setString(1, ip)
                st.setString(2, username.take(MAX_USERNAME))
                st.setBoolean(3, success)
                st.executeUpdate()
            }
        }
    }

    /** Failed attempts in the window [window], separately by IP and by name. */
    fun recentFailures(
        ip: String,
        username: String,
        window: Duration,
    ): Pair<Int, Int> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    """
                    SELECT
                      count(*) FILTER (WHERE ip = ? AND NOT success),
                      count(*) FILTER (WHERE lower(username) = lower(?) AND NOT success)
                    FROM login_attempt WHERE created_at > now() - make_interval(secs => ?)
                      AND (ip = ? OR lower(username) = lower(?))
                    """.trimIndent(),
                ).use { st ->
                    // The IP / name condition uses the indexes instead of scanning the whole table.
                    st.setString(1, ip)
                    st.setString(2, username)
                    st.setDouble(3, window.seconds.toDouble())
                    st.setString(4, ip)
                    st.setString(5, username)
                    st.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1) to rs.getInt(2)
                    }
                }
        }

    /** Deletes the account's recent failed attempts (password reset) so a new attempt is not blocked. */
    fun clearRecentFailures(
        username: String,
        window: Duration,
    ): Int =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "DELETE FROM login_attempt WHERE lower(username) = lower(?) AND NOT success " +
                        "AND created_at > now() - make_interval(secs => ?)",
                ).use { st ->
                    st.setString(1, username)
                    st.setDouble(2, window.seconds.toDouble())
                    st.executeUpdate()
                }
        }

    private fun ResultSet.toUser() =
        User(
            id = getLong("id"),
            username = getString("username"),
            displayName = getString("display_name"),
            role = Role.of(getString("role")),
            disabled = getBoolean("disabled"),
        )

    private companion object {
        const val UNIQUE_VIOLATION = "23505"
        const val MAX_USER_AGENT = 512
        const val MAX_USERNAME = 128
    }
}

private const val TOUCH_SESSION_SQL =
    "UPDATE user_session s SET last_seen_at = now(), expires_at = GREATEST(s.expires_at, ?), " +
        "user_agent = COALESCE(?, s.user_agent) WHERE s.token_hash = ? AND s.expires_at > now() " +
        "AND (s.last_seen_at < now() - interval '1 minute' OR s.user_agent IS DISTINCT FROM COALESCE(?, s.user_agent))"
