/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AdminService
import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.InvalidLibraryException
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.library.ScanService
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import java.nio.file.Files
import java.nio.file.Path

internal fun Route.recordingAdminRoutes(
    live: LiveTvContext,
    admin: AdminService,
    auth: AuthService,
    scans: ScanService?,
) {
    get("/api/v1/admin/recordings") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(settings(live, admin))
    }
    put("/api/v1/admin/recordings") {
        auth.requireAdmin(call) ?: return@put
        val body = call.receiveOrNull<RecordingSettingsDto>() ?: return@put
        call
            .guarded {
                check(body)
                val folder = body.folder?.trim()?.ifEmpty { null }
                // The library is created automatically so recordings are visible right away; an existing library over the folder is enough.
                if (folder != null && libraryOf(admin, folder) == null) {
                    val name = if (admin.language() == "cs") "Nahrávky" else "Recordings"
                    admin.libraries.add(name, LibraryType.VIDEOS.code, listOf(folder)).also { scans?.request(it.id) }
                }
                live.recorder.settings.write(body.copy(folder = folder))
                settings(live, admin)
            }?.let { call.respond(it) }
    }
}

private fun settings(
    live: LiveTvContext,
    admin: AdminService,
): RecordingSettingsDto {
    val o = live.recorder.settings.read()
    return RecordingSettingsDto(
        o.folder?.toString(),
        o.before.toMinutes().toInt(),
        o.after.toMinutes().toInt(),
        (o.minFreeBytes / RecordingSettings.GB).toInt(),
        o.users.sorted(),
        o.folder?.let { libraryOf(admin, it.toString()) },
        o.maxAgeDays,
        o.watchedAgeDays,
    )
}

private fun libraryOf(
    admin: AdminService,
    folder: String,
): String? {
    val path = Path.of(folder)
    return admin.libraries
        .list()
        .firstOrNull { lib -> lib.folders.any { path.startsWith(Path.of(it)) } }
        ?.name
}

private fun check(body: RecordingSettingsDto) {
    val ranges =
        body.beforeMinutes in 0..MAX_BEFORE &&
            body.afterMinutes in 0..MAX_AFTER &&
            body.minFreeGb in 1..MAX_FREE_GB &&
            body.maxAgeDays in 0..MAX_AGE_DAYS &&
            body.watchedAgeDays in 0..MAX_AGE_DAYS
    if (!ranges) throw InvalidLibraryException("The value is out of the allowed range", "recording-range")
    val folder = body.folder?.trim()?.ifEmpty { null } ?: return
    val path = runCatching { Path.of(folder) }.getOrNull()
    if (path?.isAbsolute != true || !Files.isDirectory(path) || !Files.isWritable(path)) {
        throw InvalidLibraryException("The server cannot write to the folder '$folder'", "recording-folder", mapOf("path" to folder))
    }
}

private const val MAX_BEFORE = 60
private const val MAX_AFTER = 180
private const val MAX_FREE_GB = 10_000
