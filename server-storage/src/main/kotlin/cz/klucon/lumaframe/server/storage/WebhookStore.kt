/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.security.SecureRandom
import java.sql.ResultSet
import java.time.Instant
import javax.sql.DataSource

/** One webhook target. */
data class Webhook(
    val id: Long,
    val name: String,
    val url: String,
    val secret: String,
    val events: List<String>,
    val enabled: Boolean,
    val lastAt: Instant?,
    val lastStatus: Int?,
    val lastError: String?,
)

/** Webhook targets with their secret and the result of the last delivery. */
class WebhookStore(
    private val dataSource: DataSource,
) {
    private val random = SecureRandom()

    fun list(): List<Webhook> =
        dataSource.connection.use { c ->
            c.prepareStatement("$SELECT ORDER BY id").use { st ->
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.hook()) } }
            }
        }

    fun get(id: Long): Webhook? =
        dataSource.connection.use { c ->
            c.prepareStatement("$SELECT WHERE id = ?").use { st ->
                st.setLong(1, id)
                st.executeQuery().use { rs -> if (rs.next()) rs.hook() else null }
            }
        }

    /** A new target with a fresh secret. */
    fun create(
        name: String,
        url: String,
        events: List<String>,
        enabled: Boolean,
    ): Webhook =
        dataSource.connection
            .use { c ->
                c
                    .prepareStatement(
                        "INSERT INTO webhook (name, url, secret, events, enabled) VALUES (?, ?, ?, ?, ?) RETURNING id",
                    ).use { st ->
                        st.setString(1, name)
                        st.setString(2, url)
                        st.setString(3, secret())
                        st.setArray(4, c.createArrayOf("text", events.toTypedArray()))
                        st.setBoolean(5, enabled)
                        st.executeQuery().use { rs ->
                            rs.next()
                            rs.getLong(1)
                        }
                    }
            }.let { get(it)!! }

    fun update(
        id: Long,
        name: String,
        url: String,
        events: List<String>,
        enabled: Boolean,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE webhook SET name = ?, url = ?, events = ?, enabled = ? WHERE id = ?").use { st ->
                st.setString(1, name)
                st.setString(2, url)
                st.setArray(3, c.createArrayOf("text", events.toTypedArray()))
                st.setBoolean(4, enabled)
                st.setLong(5, id)
                st.executeUpdate() > 0
            }
        }

    /** A new secret (the old one stops working at once). */
    fun rotateSecret(id: Long): Boolean = execute("UPDATE webhook SET secret = ? WHERE id = ?", secret(), id)

    fun delete(id: Long): Boolean = execute("DELETE FROM webhook WHERE id = ?", null, id)

    /** The result of a delivery: HTTP status (null = no answer) and error. */
    fun delivered(
        id: Long,
        status: Int?,
        error: String?,
    ) {
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE webhook SET last_at = now(), last_status = ?, last_error = ? WHERE id = ?").use { st ->
                if (status == null) st.setNull(1, java.sql.Types.INTEGER) else st.setInt(1, status)
                st.setString(2, error?.take(MAX_ERROR))
                st.setLong(3, id)
                st.executeUpdate()
            }
        }
    }

    private fun execute(
        sql: String,
        text: String?,
        id: Long,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement(sql).use { st ->
                var i = 1
                if (text != null) st.setString(i++, text)
                st.setLong(i, id)
                st.executeUpdate() > 0
            }
        }

    private fun secret(): String = ByteArray(SECRET_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    @Suppress("UNCHECKED_CAST")
    private fun ResultSet.hook() =
        Webhook(
            getLong(1),
            getString(2),
            getString(3),
            getString(4),
            (getArray(5).array as Array<String>).toList(),
            getBoolean(6),
            getTimestamp(7)?.toInstant(),
            getInt(8).takeUnless { wasNull() },
            getString(9),
        )

    private companion object {
        const val SELECT = "SELECT id, name, url, secret, events, enabled, last_at, last_status, last_error FROM webhook"
        const val SECRET_BYTES = 24
        const val MAX_ERROR = 500
    }
}
