/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.postgresql.PGConnection
import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.sql.DataSource

/** The content of a backup: versions, database tables with their columns and the server's key files. */
@Serializable
data class BackupManifest(
    val format: String,
    val formatVersion: Int,
    val serverVersion: String,
    /** The database schema version (Flyway) the data belongs to. */
    val schemaVersion: String,
    val createdAt: String,
    val tables: List<BackupTable>,
    /** Files from the configuration folder (keys), relative paths. */
    val files: List<String>,
)

@Serializable
data class BackupTable(
    val name: String,
    val columns: List<String>,
    val rows: Long,
)

/** An invalid or incompatible backup file. */
class InvalidBackupException(
    message: String,
) : IllegalArgumentException(message)

/**
 * The backup archive: a ZIP with `manifest.json`, `db/<table>.csv` (PostgreSQL COPY, CSV) and `config/<file>`.
 * Media files are not part of it, nor data the server builds again (the TV guide, sign-in attempts).
 */
object BackupArchive {
    const val FORMAT = "lumaframe.backup"
    const val FORMAT_VERSION = 1
    const val MANIFEST = "manifest.json"
    private const val DB = "db/"
    private const val CONFIG = "config/"

    /** Tables that are not backed up: Flyway's own, the TV guide (downloaded again) and short-lived records. */
    val EXCLUDED = setOf("flyway_schema_history", "live_programme", "live_check_queue", "login_attempt")

    internal val json = Json { ignoreUnknownKeys = true }

    /** Writes the database and the given configuration [files] (relative name → path) into [out]. */
    fun write(
        dataSource: DataSource,
        out: OutputStream,
        serverVersion: String,
        schemaVersion: String,
        files: Map<String, Path>,
    ): BackupManifest {
        val zip = ZipOutputStream(out)
        val tables =
            dataSource.connection.use { c ->
                c.autoCommit = false
                // One snapshot for all tables: the backup is consistent even while the server works.
                c.createStatement().use { it.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY") }
                try {
                    tables(c).map { (name, columns) ->
                        zip.putNextEntry(ZipEntry("$DB$name.csv"))
                        val rows =
                            c.unwrap(PGConnection::class.java).copyAPI.copyOut(
                                "COPY ${quote(name)} (${columns.joinToString { quote(it) }}) TO STDOUT WITH (FORMAT csv)",
                                NoClose(zip),
                            )
                        zip.closeEntry()
                        BackupTable(name, columns, rows)
                    }
                } finally {
                    c.rollback()
                    c.autoCommit = true
                }
            }
        val stored = files.filterValues { Files.isRegularFile(it) }
        stored.forEach { (name, path) ->
            zip.putNextEntry(ZipEntry("$CONFIG$name"))
            Files.copy(path, zip)
            zip.closeEntry()
        }
        val manifest =
            BackupManifest(FORMAT, FORMAT_VERSION, serverVersion, schemaVersion, Instant.now().toString(), tables, stored.keys.sorted())
        zip.putNextEntry(ZipEntry(MANIFEST))
        zip.write(json.encodeToString(BackupManifest.serializer(), manifest).toByteArray())
        zip.closeEntry()
        zip.finish()
        return manifest
    }

    /** Reads and checks the manifest: the format and that every listed table and file is in the archive. */
    fun read(zip: ZipFile): BackupManifest {
        val text = zip.getEntry(MANIFEST)?.let { e -> zip.getInputStream(e).use { String(it.readBytes()) } }
        val manifest = text?.let { runCatching { json.decodeFromString(BackupManifest.serializer(), it) }.getOrNull() }
        val missing =
            manifest
                ?.let { m -> m.tables.map { "$DB${it.name}.csv" } + m.files.map { "$CONFIG$it" } }
                ?.filter { zip.getEntry(it) == null }
                .orEmpty()
        val problem =
            when {
                text == null -> "Not a Lumaframe backup (no manifest)"
                manifest == null -> "The backup manifest is damaged"
                manifest.format != FORMAT || manifest.formatVersion > FORMAT_VERSION ->
                    "Unsupported backup format ${manifest.format} ${manifest.formatVersion}"
                missing.isNotEmpty() -> "The backup is incomplete: ${missing.take(MAX_LISTED).joinToString()}"
                manifest.files.any { it.contains("..") || it.startsWith("/") } -> "Invalid file name in the backup"
                else -> null
            }
        if (problem != null) throw InvalidBackupException(problem)
        return manifest!!
    }

    internal fun tableEntry(name: String) = "$DB$name.csv"

    internal fun fileEntry(name: String) = "$CONFIG$name"

    /** Base tables of the current schema with their stored (not generated) columns. */
    internal fun tables(c: Connection): List<Pair<String, List<String>>> =
        c
            .prepareStatement(
                "SELECT c.table_name, array_agg(c.column_name::text ORDER BY c.ordinal_position) FROM information_schema.columns c " +
                    "JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name " +
                    "WHERE c.table_schema = current_schema() AND t.table_type = 'BASE TABLE' AND c.is_generated = 'NEVER' " +
                    "GROUP BY c.table_name ORDER BY c.table_name",
            ).use { st ->
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val name = rs.getString(1)
                            @Suppress("UNCHECKED_CAST")
                            if (name !in EXCLUDED) add(name to (rs.getArray(2).array as Array<String>).toList())
                        }
                    }
                }
            }

    internal fun quote(identifier: String) = "\"" + identifier.replace("\"", "\"\"") + "\""

    private const val MAX_LISTED = 5

    /** COPY must not close the ZIP stream. */
    private class NoClose(
        out: OutputStream,
    ) : FilterOutputStream(out) {
        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) = out.write(b, off, len)

        override fun close() = flush()
    }
}
