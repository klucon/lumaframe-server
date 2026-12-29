/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Backup and restore of the server: the whole database round trip, key files and the restore at start. */
class ServerBackupsTest {
    private lateinit var db: Database
    private lateinit var config: Path

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        config = Files.createTempDirectory("lumaframe-config")
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
        if (::config.isInitialized) config.toFile().deleteRecursively()
    }

    private fun id(sql: String): Long =
        db.dataSource.connection.use { c ->
            c.createStatement().executeQuery("$sql RETURNING id").use {
                it.next()
                it.getLong(1)
            }
        }

    private fun count(sql: String): Long =
        db.dataSource.connection.use { c ->
            c.createStatement().executeQuery(sql).use {
                it.next()
                it.getLong(1)
            }
        }

    private fun seed(): Long {
        val user = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('ondrej', 'Ondřej', 'x', 'admin')")
        val library = id("INSERT INTO library (name, type) VALUES ('Filmy', 'movies')")
        val parent =
            id("INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) VALUES ($library, 'series', '/s', 'S', 'S', 1)")
        val season =
            id(
                "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, seen_scan) " +
                    "VALUES ($library, $parent, 'season', '/s/1', 'Řada, \"1\"', 'R', 1)",
            )
        OverrideStore(db.dataSource).set(season, mapOf("plot" to "\"Ruční\""), user)
        return user
    }

    @Test
    fun roundTrip() {
        Files.writeString(config.resolve("secrets.key"), "klíč")
        Files.createDirectories(config.resolve("addon-keys"))
        Files.writeString(config.resolve("addon-keys/a.pem"), "pem")
        val backups = ServerBackups(config, "1.0.0")
        seed()
        val history = count("SELECT count(*) FROM item_metadata_change")
        val file = config.resolve("b.zip")
        Files.newOutputStream(file).use { backups.write(db, it) }

        db.dataSource.connection.use { c ->
            c.createStatement().execute(
                "DELETE FROM item; DELETE FROM user_account; INSERT INTO library (name, type) VALUES ('Jiná', 'music')",
            )
        }
        ZipFile(file.toFile()).use { zip ->
            val manifest = BackupArchive.read(zip)
            assertEquals(listOf("addon-keys/a.pem", "secrets.key"), manifest.files)
            assertTrue(manifest.tables.none { it.name == "flyway_schema_history" || it.name == "live_programme" })
            db.restore(zip, manifest)
        }
        assertEquals(1, count("SELECT count(*) FROM user_account"))
        assertEquals(
            listOf("Filmy"),
            db.dataSource.connection.use { c ->
                c.createStatement().executeQuery("SELECT name FROM library").use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            },
        )
        assertEquals(2, count("SELECT count(*) FROM item"))
        assertEquals(history, count("SELECT count(*) FROM item_metadata_change"), "history triggers do not fire during the load")
        assertEquals(
            "\"Ruční\"",
            db.dataSource.connection.use { c ->
                c.createStatement().executeQuery("SELECT value::text FROM item_override").use {
                    it.next()
                    it.getString(1)
                }
            },
        )
        // Identity sequences continue after the restored rows; foreign keys exist again.
        val library = id("INSERT INTO library (name, type) VALUES ('Nová', 'movies')")
        assertTrue(library > 1)
        assertFailsWith<java.sql.SQLException> {
            id("INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) VALUES (999, 'movie', '/x', 'X', 'X', 1)")
        }
        db.migrate()
    }

    @Test
    fun restoreAtStart() {
        val backups = ServerBackups(config, "1.0.0")
        seed()
        val upload = Files.createTempFile("upload", ".zip")
        Files.newOutputStream(upload).use { backups.write(db, it) }
        assertEquals("1.0.0", backups.stage(upload, db).serverVersion)
        assertNotNull(backups.pending())
        db.dataSource.connection.use { c -> c.createStatement().execute("DELETE FROM user_account") }

        val url = System.getenv("LUMAFRAME_TEST_DATABASE_URL")!!
        assertTrue(backups.applyPending { Database(DatabaseConfig.parse(url), 2) })
        assertEquals(1, count("SELECT count(*) FROM user_account"))
        assertNull(backups.pending(), "the uploaded backup is deleted after use")
        assertTrue(backups.lastResult()!!.ok)
        assertTrue(Files.list(config.resolve("backups")).use { s -> s.anyMatch { it.fileName.toString().startsWith("before-restore-") } })
        assertFalse(backups.applyPending { error("nothing to restore") })
    }

    @Test
    fun invalidBackups() {
        val backups = ServerBackups(config, "1.0.0")
        val notZip = Files.createTempFile("x", ".zip").also { Files.writeString(it, "není zip") }
        assertFailsWith<java.util.zip.ZipException> { backups.stage(notZip, db) }
        val newer = Files.createTempFile("y", ".zip")
        Files.newOutputStream(newer).use { out ->
            java.util.zip.ZipOutputStream(out).use { z ->
                z.putNextEntry(java.util.zip.ZipEntry(BackupArchive.MANIFEST))
                z.write(
                    """{"format":"lumaframe.backup","formatVersion":1,"serverVersion":"9","schemaVersion":"999","createdAt":"x","tables":[],"files":[]}"""
                        .toByteArray(),
                )
                z.closeEntry()
            }
        }
        assertFailsWith<InvalidBackupException> { backups.stage(newer, db) }
        assertNull(backups.pending())
    }
}
