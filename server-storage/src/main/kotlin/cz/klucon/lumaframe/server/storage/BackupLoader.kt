/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import org.postgresql.PGConnection
import java.sql.Connection
import java.util.zip.ZipFile
import javax.sql.DataSource

/**
 * Loads the tables of a backup into a database whose schema has exactly the backup's version. Foreign keys are
 * removed for the load and created again afterwards (they are checked then), triggers of the application (metadata
 * history) do not fire, identity sequences continue after the restored rows. Everything runs in one transaction.
 */
internal object BackupLoader {
    fun load(
        dataSource: DataSource,
        zip: ZipFile,
        manifest: BackupManifest,
    ) {
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                val actual = BackupArchive.tables(c).toMap()
                check(manifest, actual)
                val keys = foreignKeys(c)
                keys.forEach { (table, name, _) -> exec(c, "ALTER TABLE ${q(table)} DROP CONSTRAINT ${q(name)}") }
                if (actual.isNotEmpty()) exec(c, "TRUNCATE ${actual.keys.joinToString { q(it) }}")
                val copy = c.unwrap(PGConnection::class.java).copyAPI
                manifest.tables.forEach { t ->
                    exec(c, "ALTER TABLE ${q(t.name)} DISABLE TRIGGER USER")
                    zip.getInputStream(zip.getEntry(BackupArchive.tableEntry(t.name))).use { input ->
                        copy.copyIn("COPY ${q(t.name)} (${t.columns.joinToString { q(it) }}) FROM STDIN WITH (FORMAT csv)", input)
                    }
                    exec(c, "ALTER TABLE ${q(t.name)} ENABLE TRIGGER USER")
                }
                keys.forEach { (table, name, definition) -> exec(c, "ALTER TABLE ${q(table)} ADD CONSTRAINT ${q(name)} $definition") }
                identities(c).forEach { (table, column) ->
                    c
                        .prepareStatement(
                            "SELECT setval(pg_get_serial_sequence(?, ?), COALESCE((SELECT max(${q(
                                column,
                            )}) FROM ${q(table)}), 0) + 1, false)",
                        ).use { st ->
                            st.setString(1, q(table))
                            st.setString(2, column)
                            st.executeQuery().close()
                        }
                }
                c.commit()
            } catch (e: java.sql.SQLException) {
                c.rollback()
                throw e
            } finally {
                c.autoCommit = true
            }
        }
    }

    /** Every table and column of the backup exists in the schema (names from the file are used in SQL only then). */
    private fun check(
        manifest: BackupManifest,
        actual: Map<String, List<String>>,
    ) {
        val problem =
            manifest.tables.firstNotNullOfOrNull { t ->
                val columns = actual[t.name]
                when {
                    columns == null -> "Unknown table ${t.name} in the backup"
                    !columns.containsAll(t.columns) -> "Unknown columns of ${t.name}: ${(t.columns - columns.toSet()).joinToString()}"
                    else -> null
                }
            }
        if (problem != null) throw InvalidBackupException(problem)
    }

    private fun q(identifier: String) = BackupArchive.quote(identifier)

    private fun exec(
        c: Connection,
        sql: String,
    ) {
        c.createStatement().use { it.execute(sql) }
    }

    /** (table, constraint, definition) of all foreign keys of the schema. */
    private fun foreignKeys(c: Connection): List<Triple<String, String, String>> =
        c
            .prepareStatement(
                "SELECT cl.relname, con.conname, pg_get_constraintdef(con.oid) FROM pg_constraint con " +
                    "JOIN pg_class cl ON cl.oid = con.conrelid JOIN pg_namespace n ON n.oid = cl.relnamespace " +
                    "WHERE con.contype = 'f' AND n.nspname = current_schema() ORDER BY cl.relname, con.conname",
            ).use { st ->
                st.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(Triple(rs.getString(1), rs.getString(2), rs.getString(3))) }
                }
            }

    private fun identities(c: Connection): List<Pair<String, String>> =
        c
            .prepareStatement(
                "SELECT table_name, column_name FROM information_schema.columns " +
                    "WHERE table_schema = current_schema() AND is_identity = 'YES' ORDER BY table_name",
            ).use { st -> st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1) to rs.getString(2)) } } }
}
