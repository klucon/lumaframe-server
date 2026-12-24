/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.io.path.listDirectoryEntries

/** The backup could not be created; the server does not migrate the database without it. */
class DatabaseBackupException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * A database backup with pg_dump (custom format, restore with pg_restore) into [directory]. Only the newest [keep]
 * backups are kept. The password goes to pg_dump in the environment, never on the command line.
 */
class DatabaseBackup(
    private val config: DatabaseConfig,
    private val directory: Path,
    private val pgDump: String = "pg_dump",
    private val keep: Int = KEEP,
    private val now: () -> LocalDateTime = LocalDateTime::now,
) {
    /** Creates a backup named after [label] (for example the new server version); null = pg_dump is not installed. */
    fun create(label: String): Path? {
        storing("cannot create the folder $directory") { Files.createDirectories(directory) }
        val name = "$PREFIX${label.replace(UNSAFE, "_")}-${now().format(STAMP)}.dump"
        val target = directory.resolve(name)
        val partial = directory.resolve("$name.partial")
        val process =
            try {
                ProcessBuilder(
                    pgDump,
                    "--format=custom",
                    "--no-owner",
                    "--file=$partial",
                    "--username=${config.user}",
                    "--dbname=${config.jdbcUrl.removePrefix("jdbc:")}",
                ).redirectErrorStream(true)
                    .also { it.environment()["PGPASSWORD"] = config.password }
                    .start()
            } catch (_: IOException) {
                return null
            }
        val output =
            process.inputStream
                .bufferedReader()
                .readText()
                .trim()
        val finished = process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES)
        if (!finished || process.exitValue() != 0) {
            process.destroyForcibly()
            Files.deleteIfExists(partial)
            throw DatabaseBackupException(
                output
                    .ifEmpty { "pg_dump did not finish" }
                    .lines()
                    .take(MAX_LINES)
                    .joinToString(" "),
            )
        }
        storing("cannot store the backup $target") { Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE) }
        runCatching { prune() } // an old backup that cannot be deleted does not stop the start
        return target
    }

    /** A file operation; a failure becomes a [DatabaseBackupException] with [what] and the kind of error. */
    private fun storing(
        what: String,
        block: () -> Unit,
    ) = try {
        block()
    } catch (e: IOException) {
        throw DatabaseBackupException("$what (${e.javaClass.simpleName})", e)
    }

    private fun prune() {
        directory
            .listDirectoryEntries("$PREFIX*.dump")
            .sortedByDescending { it.fileName.toString().takeLast(STAMP_WITH_SUFFIX) } // by the time in the name
            .drop(keep)
            .forEach { Files.deleteIfExists(it) }
    }

    companion object {
        const val KEEP = 3
        const val PREFIX = "lumaframe-before-"
        private const val TIMEOUT_MINUTES = 60L
        private const val MAX_LINES = 5
        private const val STAMP_WITH_SUFFIX = "yyyyMMdd-HHmmss.dump".length
        private val UNSAFE = Regex("[^A-Za-z0-9._-]")
        private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}
