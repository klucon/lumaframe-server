/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.ZipFile
import kotlin.io.path.name

/** The result of the last restore, shown in the admin. */
@Serializable
data class RestoreResult(
    val ok: Boolean,
    val at: String,
    /** When the restored backup was made and by which server version. */
    val backupCreatedAt: String?,
    val backupServerVersion: String?,
    val error: String? = null,
)

/**
 * Backup and restore of the server: a backup file for download or into a folder on a schedule; a restore is
 * uploaded in the admin and applied at the next start of the server, before anything else uses the database. Before it,
 * the current state is saved to `<config>/backups`, and when the restore fails, that state comes back.
 */
class ServerBackups(
    private val configDir: Path,
    private val serverVersion: String,
) {
    private val log = LoggerFactory.getLogger(ServerBackups::class.java)
    private val restoreDir = configDir.resolve("restore")
    private val pending = restoreDir.resolve("pending.zip")
    private val result = restoreDir.resolve("result.json")

    /** The server's key files that belong to a backup (identity, secret key, media signing, add-on keys). */
    fun keyFiles(): Map<String, Path> {
        val files = KEYS.associateWith { configDir.resolve(it) }.toMutableMap()
        val addonKeys = configDir.resolve(ADDON_KEYS)
        if (Files.isDirectory(addonKeys)) {
            Files.list(addonKeys).use { s -> s.filter { Files.isRegularFile(it) }.forEach { files["$ADDON_KEYS/${it.name}"] = it } }
        }
        return files.filterValues { Files.isRegularFile(it) }
    }

    fun write(
        db: Database,
        out: OutputStream,
    ): BackupManifest = BackupArchive.write(db.dataSource, out, serverVersion, db.schemaVersion().orEmpty(), keyFiles())

    /** A backup into [folder]; only the newest [keep] backups made this way stay there. Returns the file. */
    fun writeTo(
        db: Database,
        folder: Path,
        keep: Int,
    ): Path {
        Files.createDirectories(folder)
        val file = folder.resolve("$PREFIX${FILE_TIME.format(Instant.now())}.zip")
        val part = folder.resolve(file.name + ".part")
        Files.newOutputStream(part).use { write(db, it) }
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        Files
            .list(folder)
            .use { s -> s.filter { it.name.startsWith(PREFIX) && it.name.endsWith(".zip") }.sorted(Comparator.reverseOrder()).toList() }
            .drop(keep.coerceAtLeast(1))
            .forEach { Files.deleteIfExists(it) }
        return file
    }

    /**
     * Checks an uploaded backup and prepares it for the next start. A backup of a newer server is refused (the schema
     * would not fit). Returns its manifest.
     */
    fun stage(
        upload: Path,
        db: Database,
    ): BackupManifest {
        val manifest = ZipFile(upload.toFile()).use { BackupArchive.read(it) }
        val latest =
            db.latestVersion()?.let {
                org.flywaydb.core.api.MigrationVersion
                    .fromVersion(it)
            }
        if (latest == null ||
            org.flywaydb.core.api.MigrationVersion
                .fromVersion(manifest.schemaVersion) > latest
        ) {
            throw InvalidBackupException("The backup comes from a newer server (${manifest.serverVersion}); update this server first")
        }
        Files.createDirectories(restoreDir)
        Files.move(upload, pending, StandardCopyOption.REPLACE_EXISTING)
        restrict(pending)
        return manifest
    }

    fun pending(): BackupManifest? =
        if (Files.isRegularFile(pending)) runCatching { ZipFile(pending.toFile()).use { BackupArchive.read(it) } }.getOrNull() else null

    fun cancel(): Boolean = Files.deleteIfExists(pending)

    fun lastResult(): RestoreResult? =
        if (Files.isRegularFile(result)) {
            runCatching { BackupArchive.json.decodeFromString(RestoreResult.serializer(), Files.readString(result)) }.getOrNull()
        } else {
            null
        }

    /** Applies a prepared restore at start, before the server opens the database for itself; true = restored. */
    fun applyPending(open: () -> Database): Boolean {
        if (!Files.isRegularFile(pending)) return false
        val outcome =
            runCatching {
                ZipFile(pending.toFile()).use { zip ->
                    val manifest = BackupArchive.read(zip)
                    open().use { db -> restoreWithFallback(db, zip, manifest) }
                    manifest.files.forEach { name -> extract(zip, name) }
                    manifest
                }
            }
        val manifest = outcome.getOrNull()
        val error = outcome.exceptionOrNull()
        if (error == null) log.info("Restored from the backup of {}", manifest?.createdAt) else log.error("The restore failed", error)
        Files.writeString(
            result,
            BackupArchive.json.encodeToString(
                RestoreResult.serializer(),
                RestoreResult(error == null, Instant.now().toString(), manifest?.createdAt, manifest?.serverVersion, error?.message),
            ),
        )
        Files.deleteIfExists(pending) // it contains keys and passwords – it is not kept after use
        return error == null
    }

    private fun restoreWithFallback(
        db: Database,
        zip: ZipFile,
        manifest: BackupManifest,
    ) {
        val safety =
            if (db.schemaVersion() != null) {
                configDir.resolve("backups").let { dir ->
                    Files.createDirectories(dir)
                    dir.resolve("before-restore-${FILE_TIME.format(Instant.now())}.zip").also { f ->
                        Files.newOutputStream(f).use { write(db, it) }
                        restrict(f)
                    }
                }
            } else {
                null
            }
        try {
            db.restore(zip, manifest)
        } catch (e: java.sql.SQLException) {
            safety?.let { f -> ZipFile(f.toFile()).use { s -> db.restore(s, BackupArchive.read(s)) } }
            throw e
        } catch (e: InvalidBackupException) {
            safety?.let { f -> ZipFile(f.toFile()).use { s -> db.restore(s, BackupArchive.read(s)) } }
            throw e
        }
    }

    private fun extract(
        zip: ZipFile,
        name: String,
    ) {
        val target = configDir.resolve(name).normalize()
        require(target.startsWith(configDir.normalize())) { "Invalid file in the backup: $name" }
        Files.createDirectories(target.parent)
        zip.getInputStream(zip.getEntry(BackupArchive.fileEntry(name))).use { Files.copy(it, target, StandardCopyOption.REPLACE_EXISTING) }
        restrict(target)
    }

    private fun restrict(file: Path) {
        runCatching { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")) }
    }

    companion object {
        const val PREFIX = "lumaframe-backup-"
        private const val ADDON_KEYS = "addon-keys"

        // ServerIdentity, SecretBox and MediaSigner keep their keys under these names.
        private val KEYS = listOf("server-identity.key", "server-identity.pub", "secrets.key", "media-signing.key")
        val FILE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault())
    }
}

/** Scheduled backups into a folder: the folder (empty = off) and how many backups to keep. */
class BackupSettings(
    private val store: SetupStore,
) {
    fun folder(): Path? = store.setting(FOLDER)?.takeIf { it.isNotBlank() }?.let { Path.of(it) }

    fun keep(): Int = store.setting(KEEP)?.toIntOrNull() ?: DEFAULT_KEEP

    fun write(
        folder: String?,
        keep: Int,
    ) {
        store.setSetting(FOLDER, folder.orEmpty().trim())
        store.setSetting(KEEP, keep.toString())
    }

    companion object {
        const val DEFAULT_KEEP = 7
        const val MAX_KEEP = 100
        private const val FOLDER = "backup.folder"
        private const val KEEP = "backup.keep"
    }
}
