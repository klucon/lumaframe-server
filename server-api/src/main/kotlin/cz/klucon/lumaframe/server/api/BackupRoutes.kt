/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.storage.BackupManifest
import cz.klucon.lumaframe.server.storage.BackupSettings
import cz.klucon.lumaframe.server.storage.InvalidBackupException
import cz.klucon.lumaframe.server.storage.RestoreResult
import cz.klucon.lumaframe.server.storage.ServerBackups
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.time.LocalDate

/** Backup and restore in the admin. */
class BackupContext(
    val backups: ServerBackups,
    val settings: BackupSettings,
    /** Writes a backup of the running server. */
    val write: (java.io.OutputStream) -> BackupManifest,
    /** Checks an uploaded backup and prepares it for the next start. */
    val stage: (java.nio.file.Path) -> BackupManifest,
)

@Serializable
data class BackupInfoResponse(
    val serverVersion: String,
    val createdAt: String,
    val tables: Int,
    val rows: Long,
)

@Serializable
data class RestoreResultResponse(
    val ok: Boolean,
    val at: String,
    val backupCreatedAt: String?,
    val backupServerVersion: String?,
    val error: String?,
)

@Serializable
data class BackupStatusResponse(
    /** A restore waiting for the server restart; null = none. */
    val pending: BackupInfoResponse?,
    val lastRestore: RestoreResultResponse?,
    /** Folder for scheduled backups (the "backup" task); null = off. */
    val folder: String?,
    val keep: Int,
)

@Serializable
data class BackupSettingsRequest(
    val folder: String? = null,
    val keep: Int = BackupSettings.DEFAULT_KEEP,
)

private fun RestoreResult.response() = RestoreResultResponse(ok, at, backupCreatedAt, backupServerVersion, error)

private fun BackupManifest.info() = BackupInfoResponse(serverVersion, createdAt, tables.size, tables.sumOf { it.rows })

/** Administration → Backup: download, scheduled backups into a folder and restore at the next start. */
internal fun Route.backupRoutes(
    ctx: BackupContext,
    auth: AuthService,
) {
    get("/api/v1/admin/backup") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val pending = withContext(Dispatchers.IO) { ctx.backups.pending() }
        call.respond(
            BackupStatusResponse(
                pending?.info(),
                ctx.backups.lastResult()?.response(),
                ctx.settings.folder()?.toString(),
                ctx.settings.keep(),
            ),
        )
    }
    get("/api/v1/admin/backup/download") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment
                .withParameter(
                    ContentDisposition.Parameters.FileName,
                    "${ServerBackups.PREFIX}${LocalDate.now()}.zip",
                ).toString(),
        )
        call.respondOutputStream(ContentType.Application.Zip) { ctx.write(this) }
    }
    put("/api/v1/admin/backup/settings") {
        auth.requireAdmin(call) ?: return@put
        val body = call.receiveOrNull<BackupSettingsRequest>() ?: return@put
        val folder = body.folder?.trim().orEmpty()
        if (body.keep !in 1..BackupSettings.MAX_KEEP || (folder.isNotEmpty() && !folder.startsWith("/"))) {
            return@put call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Invalid backup settings", "backup-settings")
        }
        ctx.settings.write(folder, body.keep)
        call.respond(HttpStatusCode.NoContent)
    }
    restoreRoutes(ctx, auth)
}

/** Uploading a backup for the restore at the next start, and cancelling it. */
private fun Route.restoreRoutes(
    ctx: BackupContext,
    auth: AuthService,
) {
    post("/api/v1/admin/backup/restore") {
        auth.requireAdmin(call) ?: return@post
        val upload = withContext(Dispatchers.IO) { Files.createTempFile("lumaframe-restore", ".zip") }
        try {
            val manifest =
                withContext(Dispatchers.IO) {
                    call.receiveChannel().toInputStream().use { input -> Files.newOutputStream(upload).use { input.copyTo(it) } }
                    ctx.stage(upload)
                }
            call.respond(HttpStatusCode.Accepted, manifest.info())
        } catch (e: InvalidBackupException) {
            call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", e.message ?: "Invalid backup", "backup-invalid")
        } catch (e: java.util.zip.ZipException) {
            call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", e.message ?: "Not a ZIP file", "backup-invalid")
        } finally {
            withContext(Dispatchers.IO) { Files.deleteIfExists(upload) }
        }
    }
    delete("/api/v1/admin/backup/restore") {
        auth.requireAdmin(call) ?: return@delete
        if (ctx.backups.cancel()) call.respond(HttpStatusCode.NoContent) else call.respond(HttpStatusCode.NotFound)
    }
}
