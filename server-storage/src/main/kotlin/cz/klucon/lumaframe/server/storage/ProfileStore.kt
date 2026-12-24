/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import cz.klucon.lumaframe.server.domain.LibraryAccess
import cz.klucon.lumaframe.server.domain.Profile
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/** A profile with the same name already exists for the account. */
class ProfileNameTakenException(
    name: String,
) : IllegalArgumentException("Profile '$name' already exists")

/** A profile change; null = unchanged. For [pinHash] an empty string means removing the PIN. */
data class ProfileChange(
    val name: String? = null,
    val pinHash: String? = null,
    val access: LibraryAccess? = null,
    val child: Boolean? = null,
)

/** Account profiles, the main profile PIN, library access and the session's active profile. */
class ProfileStore(
    private val dataSource: DataSource,
) {
    /** Playback preferences in the same database. */
    val preferences = PreferenceStore(dataSource)

    fun list(userId: Long): List<Profile> =
        dataSource.connection.use { c ->
            val libraries = profileLibraries(c, userId)
            c
                .prepareStatement(
                    "SELECT id, name, pin_hash IS NOT NULL, all_libraries, child FROM user_profile WHERE user_id = ? ORDER BY id",
                ).use { st ->
                    st.setLong(1, userId)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                val id = rs.getLong(1)
                                add(
                                    Profile(
                                        id,
                                        userId,
                                        rs.getString(2),
                                        rs.getBoolean(3),
                                        rs.getBoolean(4),
                                        libraries[id].orEmpty(),
                                        rs.getBoolean(5),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    fun find(
        userId: Long,
        id: Long,
    ): Profile? = list(userId).firstOrNull { it.id == id }

    fun count(userId: Long): Int =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT count(*) FROM user_profile WHERE user_id = ?").use { st ->
                st.setLong(1, userId)
                st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
        }

    fun create(
        userId: Long,
        name: String,
        pinHash: String?,
        access: LibraryAccess,
        child: Boolean = false,
    ): Profile =
        transaction { c ->
            val id =
                c
                    .prepareStatement(
                        "INSERT INTO user_profile (user_id, name, pin_hash, all_libraries, child) VALUES (?, ?, ?, ?, ?) RETURNING id",
                    ).use { st ->
                        st.setLong(1, userId)
                        st.setString(2, name)
                        st.setString(3, pinHash)
                        st.setBoolean(4, access.all)
                        st.setBoolean(5, child)
                        uniqueName(name) { st.executeQuery().use { rs -> rs.next().let { rs.getLong(1) } } }
                    }
            replaceLibraries(c, "profile_library", "profile_id", id, access.libraryIds)
            Profile(id, userId, name, pinHash != null, access.all, access.libraryIds, child)
        }

    fun update(
        userId: Long,
        id: Long,
        change: ProfileChange,
    ): Profile? {
        val updated =
            transaction { c ->
                val exists =
                    c
                        .prepareStatement(
                            "UPDATE user_profile SET name = coalesce(CAST(? AS TEXT), name), pin_hash = CASE " +
                                "WHEN CAST(? AS TEXT) IS NULL THEN pin_hash WHEN CAST(? AS TEXT) = '' THEN NULL " +
                                "ELSE CAST(? AS TEXT) END, " +
                                "all_libraries = coalesce(CAST(? AS BOOLEAN), all_libraries), " +
                                "child = coalesce(CAST(? AS BOOLEAN), child) WHERE id = ? AND user_id = ?",
                        ).use { st ->
                            st.setString(1, change.name)
                            repeat(PIN_PARAMS) { st.setString(2 + it, change.pinHash) }
                            st.setObject(5, change.access?.all, java.sql.Types.BOOLEAN)
                            st.setObject(6, change.child, java.sql.Types.BOOLEAN)
                            st.setLong(7, id)
                            st.setLong(8, userId)
                            uniqueName(change.name.orEmpty()) { st.executeUpdate() } > 0
                        }
                if (exists && change.access != null) replaceLibraries(c, "profile_library", "profile_id", id, change.access.libraryIds)
                exists
            }
        return if (updated) find(userId, id) else null
    }

    fun delete(
        userId: Long,
        id: Long,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM user_profile WHERE id = ? AND user_id = ?").use { st ->
                st.setLong(1, id)
                st.setLong(2, userId)
                st.executeUpdate() > 0
            }
        }

    /** The PIN hash: [profileId] null = the main profile (account). */
    fun pinHash(
        userId: Long,
        profileId: Long?,
    ): String? =
        dataSource.connection.use { c ->
            val sql =
                if (profileId == null) {
                    "SELECT pin_hash FROM user_account WHERE id = ?"
                } else {
                    "SELECT pin_hash FROM user_profile WHERE user_id = ? AND id = ?"
                }
            c.prepareStatement(sql).use { st ->
                st.setLong(1, userId)
                if (profileId != null) st.setLong(2, profileId)
                st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    fun setAccountPin(
        userId: Long,
        pinHash: String?,
    ) {
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE user_account SET pin_hash = ? WHERE id = ?").use { st ->
                st.setString(1, pinHash)
                st.setLong(2, userId)
                st.executeUpdate()
            }
        }
    }

    fun accountAccess(userId: Long): LibraryAccess =
        dataSource.connection.use { c ->
            val all =
                c.prepareStatement("SELECT all_libraries FROM user_account WHERE id = ?").use { st ->
                    st.setLong(1, userId)
                    st.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
                }
            val ids =
                c.prepareStatement("SELECT library_id FROM user_library WHERE user_id = ?").use { st ->
                    st.setLong(1, userId)
                    st.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getLong(1)) } }
                }
            LibraryAccess(all, ids)
        }

    fun setAccountAccess(
        userId: Long,
        access: LibraryAccess,
    ): Boolean =
        transaction { c ->
            val exists =
                c
                    .prepareStatement(
                        "UPDATE user_account SET all_libraries = ? WHERE id = ?",
                    ).use { st ->
                        st.setBoolean(1, access.all)
                        st.setLong(2, userId)
                        st.executeUpdate() > 0
                    }
            if (exists) replaceLibraries(c, "user_library", "user_id", userId, access.libraryIds)
            exists
        }

    /** Switches the session's active profile; [profileId] null = the main profile. */
    fun setSessionProfile(
        tokenHash: String,
        profileId: Long?,
    ) {
        dataSource.connection.use { c ->
            // The profile must belong to the session's user – a safeguard even outside ProfileService.
            c
                .prepareStatement(
                    "UPDATE user_session s SET profile_id = ? WHERE token_hash = ? AND (CAST(? AS bigint) IS NULL OR EXISTS " +
                        "(SELECT 1 FROM user_profile p WHERE p.id = CAST(? AS bigint) AND p.user_id = s.user_id))",
                ).use { st ->
                    if (profileId == null) st.setNull(1, java.sql.Types.BIGINT) else st.setLong(1, profileId)
                    st.setString(2, tokenHash)
                    st.setObject(3, profileId, java.sql.Types.BIGINT)
                    st.setObject(4, profileId, java.sql.Types.BIGINT)
                    st.executeUpdate()
                }
        }
    }

    private fun profileLibraries(
        c: Connection,
        userId: Long,
    ): Map<Long, Set<Long>> =
        c
            .prepareStatement(
                "SELECT pl.profile_id, pl.library_id FROM profile_library pl " +
                    "JOIN user_profile p ON p.id = pl.profile_id WHERE p.user_id = ?",
            ).use { st ->
                st.setLong(1, userId)
                st.executeQuery().use { rs ->
                    val map = mutableMapOf<Long, MutableSet<Long>>()
                    while (rs.next()) map.getOrPut(rs.getLong(1)) { mutableSetOf() }.add(rs.getLong(2))
                    map
                }
            }

    private fun replaceLibraries(
        c: Connection,
        table: String,
        column: String,
        ownerId: Long,
        libraryIds: Set<Long>,
    ) {
        c.prepareStatement("DELETE FROM $table WHERE $column = ?").use { st ->
            st.setLong(1, ownerId)
            st.executeUpdate()
        }
        if (libraryIds.isEmpty()) return
        // Non-existent libraries are silently skipped (they may have been deleted in the meantime).
        c.prepareStatement("INSERT INTO $table ($column, library_id) SELECT ?, id FROM library WHERE id = ANY (?)").use { st ->
            st.setLong(1, ownerId)
            st.setArray(2, c.createArrayOf("bigint", libraryIds.toTypedArray()))
            st.executeUpdate()
        }
    }

    private fun <T> uniqueName(
        name: String,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (e: SQLException) {
            if (e.sqlState == UNIQUE_VIOLATION) throw ProfileNameTakenException(name)
            throw e
        }

    private fun <T> transaction(block: (Connection) -> T): T =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                block(c).also { c.commit() }
            } catch (e: SQLException) {
                c.rollback()
                throw e
            } catch (e: IllegalArgumentException) {
                c.rollback()
                throw e
            }
        }

    private companion object {
        const val UNIQUE_VIOLATION = "23505"
        const val PIN_PARAMS = 3
    }
}
