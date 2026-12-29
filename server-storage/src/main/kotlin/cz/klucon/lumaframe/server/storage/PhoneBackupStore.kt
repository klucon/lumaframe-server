/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.Instant
import javax.sql.DataSource

/** What the user has backed up from phones: [count] files, the last at [lastAt]. */
data class PhoneBackupStats(
    val count: Int,
    val lastAt: Instant?,
)

/** Photo backup from phones: uploaded files of a user by content hash. */
class PhoneBackupStore(
    private val dataSource: DataSource,
) {
    /** The hashes of [hashes] the user already has on the server. */
    fun existing(
        userId: Long,
        hashes: Collection<String>,
    ): Set<String> =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT sha256 FROM phone_backup WHERE user_id = ? AND sha256 = ANY (?)").use { st ->
                st.setLong(1, userId)
                st.setArray(2, c.createArrayOf("text", hashes.toTypedArray()))
                st.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
            }
        }

    /** Records an uploaded file; false = the user already had it (a parallel upload). */
    fun add(
        userId: Long,
        libraryId: Long,
        sha256: String,
        path: String,
        sizeBytes: Long,
    ): Boolean =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO phone_backup (user_id, library_id, sha256, path, size_bytes) " +
                        "VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                ).use { st ->
                    st.setLong(1, userId)
                    st.setLong(2, libraryId)
                    st.setString(3, sha256)
                    st.setString(4, path)
                    st.setLong(5, sizeBytes)
                    st.executeUpdate() > 0
                }
        }

    fun stats(userId: Long): PhoneBackupStats =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT count(*)::int, max(created_at) FROM phone_backup WHERE user_id = ?").use { st ->
                st.setLong(1, userId)
                st.executeQuery().use { rs ->
                    rs.next()
                    PhoneBackupStats(rs.getInt(1), rs.getTimestamp(2)?.toInstant())
                }
            }
        }
}
