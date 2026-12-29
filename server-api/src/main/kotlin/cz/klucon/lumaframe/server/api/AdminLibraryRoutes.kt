/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AdminService
import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.library.ScanService
import cz.klucon.lumaframe.server.platform.SystemStatus
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.util.Optional

// Server overview and library editing (split out of AdminRoutes because of its size).

/** The server overview for the Dashboard. */
internal fun Route.overviewRoute(
    admin: AdminService,
    auth: AuthService,
    ctx: AdminContext,
) {
    get("/api/v1/admin/overview") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val counts = admin.overview()
        val media =
            ctx.environment.folders
                .roots()
                .map { "media:${it.fileName ?: it}" to it }
        val status = SystemStatus.read(ctx.storagePaths + media)
        val usage = ctx.resources.read()
        call.respond(
            OverviewResponse(
                ctx.info.name,
                ctx.info.version,
                ctx.info.serverId,
                ctx.databaseHealthy(),
                counts.getValue("users"),
                counts.getValue("libraries"),
                counts.getValue("sessions"),
                admin.language(),
                admin.metadata.language(),
                admin.metadata.country(),
                ctx.environment.port,
                ctx.environment.bindAddress,
                ctx.environment.publicUrl,
                ctx.trustedProxies,
                status.uptimeSeconds,
                usage.memoryUsedBytes,
                usage.memoryLimitBytes,
                usage.memoryLimited,
                usage.memoryCacheBytes,
                usage.hostMemoryUsedBytes,
                usage.hostMemoryTotalBytes,
                usage.cpuPercent,
                usage.loadAverage,
                status.memoryUsedBytes,
                status.memoryMaxBytes,
                status.processors,
                status.disks.map { DiskResponse(it.labels, it.totalBytes, it.freeBytes) },
                ctx.update(),
            ),
        )
    }
}

/** A server event: `kind` = server | addon | scan | login | playback, `level` = info | error. */
@Serializable
data class ServerEventResponse(
    val at: String,
    val kind: String,
    val level: String,
    /** What the event is about (library, add-on, user name), shown before the text; null = nothing. */
    val subject: String?,
    /** The English text; clients with a template for [code] show it in the user's language instead. */
    val message: String,
    val code: String?,
    val params: Map<String, String>,
)

/** Server events of the last 90 days, newest first; `?kind=` filters the kind. */
internal fun Route.serverEventsRoute(
    auth: AuthService,
    ctx: AdminContext,
) {
    get("/api/v1/admin/events") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val q = call.request.queryParameters
        val kind = q["kind"]?.takeIf { it in EVENT_KINDS }
        val limit = q["limit"]?.toIntOrNull()?.coerceIn(1, MAX_EVENTS) ?: DEFAULT_EVENTS
        val events = ctx.events?.let { store -> withContext(Dispatchers.IO) { store.recent(limit, kind) } }.orEmpty()
        call.respond(
            events.map {
                ServerEventResponse(it.at.toString(), it.kind, it.level, it.subject, it.text.message, it.text.code, it.text.params)
            },
        )
    }
}

private val EVENT_KINDS = setOf("server", "addon", "scan", "login", "playback")
private const val DEFAULT_EVENTS = 50
private const val MAX_EVENTS = 200

/** Library editing: name, type, folders and metadata language. */
internal fun Route.libraryPatch(
    admin: AdminService,
    auth: AuthService,
    scans: ScanService?,
) {
    patch("/api/v1/admin/libraries/{id}") {
        auth.requireAdmin(call) ?: return@patch
        val body = call.receiveOrNull<LibraryUpdateRequest>() ?: return@patch
        val id = call.idOrNotFound() ?: return@patch
        // guarded returns null on an error (already answered); an empty Optional means the library does not exist.
        val lib =
            call.guarded {
                val updated = admin.libraries.update(id, body.name, body.type, body.folders)
                val language = body.metadataLanguage?.let { admin.libraries.setMetadataLanguage(id, it) }
                val inbox = body.inbox?.let { admin.libraries.setInbox(id, it) }
                val vault = body.vault?.let { admin.libraries.setVault(id, it) }
                Optional.ofNullable(vault ?: inbox ?: language ?: updated)
            } ?: return@patch
        if (lib.isPresent) rescanIfChanged(scans, id, body)
        if (lib.isPresent) call.respond(lib.get().toResponse()) else call.notFound("The library does not exist", "library")
    }
}
