/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import cz.klucon.lumaframe.server.api.BackupContext
import cz.klucon.lumaframe.server.platform.AppConfig
import cz.klucon.lumaframe.server.storage.BackupSettings
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.DatabaseConfig
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.ServerBackups
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TaskSchedule
import cz.klucon.lumaframe.server.storage.TaskScheduler
import java.time.LocalTime
import kotlin.io.path.name

private const val BACKUP_HOUR = 4
private const val BACKUP_MINUTE = 30
private const val RESTORE_POOL = 2

/** The log level, and a restore uploaded in the admin is applied before the server loads its keys and opens the database. */
internal fun prepareStart(
    config: AppConfig,
    version: String,
) {
    Logging.setLevel(config.logLevel)
    ServerBackups(config.configDir, version).applyPending { Database(DatabaseConfig.parse(config.databaseUrl), RESTORE_POOL) }
}

/** Backups in the admin and the nightly backup into the folder from the settings (off until a folder is set). */
internal fun backupContext(
    db: Database,
    config: AppConfig,
    version: String,
    tasks: TaskScheduler,
): BackupContext {
    val backups = ServerBackups(config.configDir, version)
    val settings = BackupSettings(SetupStore(db.dataSource))
    tasks.register("backup", TaskSchedule.Daily(LocalTime.of(BACKUP_HOUR, BACKUP_MINUTE)), heavy = true) {
        val folder = settings.folder()
        if (folder == null) {
            EventText.of("task.backup-off", "no folder set")
        } else {
            EventText.of("task.backup", "saved {file}", "file" to backups.writeTo(db, folder, settings.keep()).name)
        }
    }
    return BackupContext(backups, settings, { backups.write(db, it) }, { backups.stage(it, db) })
}
