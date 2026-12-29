/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.domain.LibraryType
import java.sql.SQLException
import javax.sql.DataSource

/** The library name or one of the folders is already in use. */
class LibraryConflictException(
    message: String,
) : IllegalArgumentException(message)

/** Server and library settings. */
class SetupStore(
    private val dataSource: DataSource,
) {
    fun setting(key: String): String? =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT value FROM server_setting WHERE key = ?").use { st ->
                st.setString(1, key)
                st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    fun setSetting(
        key: String,
        value: String,
    ) {
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO server_setting (key, value) VALUES (?, ?) " +
                        "ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value, updated_at = now()",
                ).use { st ->
                    st.setString(1, key)
                    st.setString(2, value)
                    st.executeUpdate()
                }
        }
        if (key == SortCollation.SERVER_LANGUAGE) SortCollation.use(value)
    }

    fun createLibrary(
        name: String,
        type: LibraryType,
        folders: List<String>,
    ): Library =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                val id =
                    c.prepareStatement("INSERT INTO library (name, type) VALUES (?, ?) RETURNING id").use { st ->
                        st.setString(1, name)
                        st.setString(2, type.code)
                        st.executeQuery().use { rs ->
                            rs.next()
                            rs.getLong(1)
                        }
                    }
                c.prepareStatement("INSERT INTO library_folder (library_id, path) VALUES (?, ?)").use { st ->
                    folders.forEach { path ->
                        st.setLong(1, id)
                        st.setString(2, path)
                        st.addBatch()
                    }
                    st.executeBatch()
                }
                c.commit()
                Library(id, name, type, folders)
            } catch (e: SQLException) {
                c.rollback()
                if (e.sqlState == UNIQUE_VIOLATION || e.nextException?.sqlState == UNIQUE_VIOLATION) {
                    throw LibraryConflictException("A library with the same name or one of the folders already exists")
                }
                throw e
            }
        }

    /** Changes the library name, type and/or folders (null = unchanged); returns null if it does not exist. */
    fun updateLibrary(
        id: Long,
        name: String?,
        type: LibraryType?,
        folders: List<String>?,
    ): Library? {
        // The result is read only after the connection is returned – a second pool connection inside the first would deadlock under load.
        val updated = saveLibrary(id, name, type, folders)
        return if (updated) libraries().firstOrNull { it.id == id } else null
    }

    private fun saveLibrary(
        id: Long,
        name: String?,
        type: LibraryType?,
        folders: List<String>?,
    ): Boolean =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                val updated =
                    c.prepareStatement("UPDATE library SET name = COALESCE(?, name), type = COALESCE(?, type) WHERE id = ?").use { st ->
                        st.setString(1, name)
                        st.setString(2, type?.code)
                        st.setLong(3, id)
                        st.executeUpdate() > 0
                    }
                if (updated && folders != null) replaceFolders(c, id, folders)
                c.commit()
                updated
            } catch (e: SQLException) {
                c.rollback()
                if (e.sqlState == UNIQUE_VIOLATION || e.nextException?.sqlState == UNIQUE_VIOLATION) {
                    throw LibraryConflictException("A library with the same name or one of the folders already exists")
                }
                throw e
            }
        }

    private fun replaceFolders(
        c: java.sql.Connection,
        id: Long,
        folders: List<String>,
    ) {
        c.prepareStatement("DELETE FROM library_folder WHERE library_id = ? AND NOT inbox").use { st ->
            st.setLong(1, id)
            st.executeUpdate()
        }
        c.prepareStatement("INSERT INTO library_folder (library_id, path) VALUES (?, ?)").use { st ->
            folders.forEach { path ->
                st.setLong(1, id)
                st.setString(2, path)
                st.addBatch()
            }
            st.executeBatch()
        }
    }

    /** Sets (or with [path] = null removes) the library's "inbox" folder; false = the library does not exist. */
    fun setInbox(
        id: Long,
        path: String?,
    ): Boolean =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                val exists = update(c, "UPDATE library SET name = name WHERE id = ?", id) > 0
                if (exists) update(c, "DELETE FROM library_folder WHERE library_id = ? AND inbox", id)
                if (exists && path != null) update(c, "INSERT INTO library_folder (library_id, path, inbox) VALUES (?, ?, true)", id, path)
                c.commit()
                exists
            } catch (e: SQLException) {
                c.rollback()
                if (e.sqlState == UNIQUE_VIOLATION) throw LibraryConflictException("The folder already belongs to a library")
                throw e
            }
        }

    private fun update(
        c: java.sql.Connection,
        sql: String,
        id: Long,
        text: String? = null,
    ): Int =
        c.prepareStatement(sql).use { st ->
            st.setLong(1, id)
            if (text != null) st.setString(2, text)
            st.executeUpdate()
        }

    /** The library's metadata language; null = by the server. */
    fun setMetadataLanguage(
        id: Long,
        language: String?,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE library SET metadata_language = ? WHERE id = ?").use { st ->
                st.setString(1, language)
                st.setLong(2, id)
                st.executeUpdate() > 0
            }
        }

    /** Vault: the library is hidden behind the vault PIN. */
    fun setVault(
        id: Long,
        vault: Boolean,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE library SET vault = ? WHERE id = ?").use { st ->
                st.setBoolean(1, vault)
                st.setLong(2, id)
                st.executeUpdate() > 0
            }
        }

    /** The vault PIN hash; null = not set. */
    fun vaultPinHash(): String? =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT pin_hash FROM vault_pin WHERE id = 1").use { st ->
                st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    /** Sets the vault PIN hash, null = removes it. */
    fun setVaultPinHash(hash: String?) {
        dataSource.connection.use { c ->
            val sql =
                if (hash == null) {
                    "DELETE FROM vault_pin WHERE id = 1"
                } else {
                    "INSERT INTO vault_pin (id, pin_hash) VALUES (1, ?) " +
                        "ON CONFLICT (id) DO UPDATE SET pin_hash = EXCLUDED.pin_hash, updated_at = now()"
                }
            c.prepareStatement(sql).use { st ->
                if (hash != null) st.setString(1, hash)
                st.executeUpdate()
            }
        }
    }

    fun deleteLibrary(id: Long): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM library WHERE id = ?").use { st ->
                st.setLong(1, id)
                st.executeUpdate() > 0
            }
        }

    fun libraries(): List<Library> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT l.id, l.name, l.type, l.metadata_language, l.vault, " +
                        "array_remove(array_agg(f.path ORDER BY f.path), NULL) AS folders, " +
                        "max(f.path) FILTER (WHERE f.inbox) AS inbox " +
                        "FROM library l LEFT JOIN library_folder f ON f.library_id = l.id GROUP BY l.id ORDER BY l.id",
                ).use { st ->
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                @Suppress("UNCHECKED_CAST")
                                val folders = (rs.getArray("folders").array as Array<String>).toList()
                                add(
                                    Library(
                                        rs.getLong("id"),
                                        rs.getString("name"),
                                        LibraryType.of(rs.getString("type"))!!,
                                        folders,
                                        rs.getString("metadata_language"),
                                        rs.getString("inbox"),
                                        rs.getBoolean("vault"),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    private companion object {
        const val UNIQUE_VIOLATION = "23505"
    }
}
