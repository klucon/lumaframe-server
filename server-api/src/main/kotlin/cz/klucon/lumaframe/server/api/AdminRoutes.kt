/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AdminService
import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.domain.ServerInfo
import cz.klucon.lumaframe.server.library.ScanService
import cz.klucon.lumaframe.server.platform.ResourceMonitor
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import java.nio.file.Path
import java.util.Optional

@Serializable
data class OverviewResponse(
    val name: String,
    val version: String,
    val serverId: String,
    val databaseHealthy: Boolean,
    val users: Long,
    val libraries: Long,
    val activeSessions: Long,
    val language: String,
    /** The server's metadata language and country. */
    val metadataLanguage: String,
    val metadataCountry: String,
    val port: Int,
    val bindAddress: String,
    val publicUrl: String?,
    val trustedProxies: List<String>,
    val uptimeSeconds: Long,
    /** Memory the server holds (the container without the file cache, including ffmpeg). */
    val memoryUsedBytes: Long,
    /** The container memory limit, without a limit the computer's RAM. */
    val memoryMaxBytes: Long,
    val memoryLimited: Boolean,
    /** The file cache in the container (reclaimable). */
    val memoryCacheBytes: Long,
    val hostMemoryUsedBytes: Long?,
    val hostMemoryTotalBytes: Long?,
    /** CPU usage by the server in % of all cores (average since the last read). */
    val cpuPercent: Double?,
    val loadAverage: Double?,
    /** Java memory (heap) – supplementary data. */
    val heapUsedBytes: Long,
    val heapMaxBytes: Long,
    val processors: Int,
    val disks: List<DiskResponse>,
    /** A newer released version; null = up to date, not checked yet or the check is turned off. */
    val update: UpdateResponse?,
)

@Serializable
data class UpdateResponse(
    val version: String,
    /** Release notes. */
    val url: String,
    val publishedAt: String?,
)

@Serializable
data class DiskResponse(
    val labels: List<String>,
    val totalBytes: Long,
    val freeBytes: Long,
)

@Serializable
data class AdminSessionResponse(
    val id: String,
    val username: String,
    val displayName: String,
    val ip: String?,
    val userAgent: String?,
    val createdAt: String,
    val lastSeenAt: String,
    val current: Boolean,
    /** Playback capabilities of the device. */
    val device: DeviceResponse? = null,
)

@Serializable
data class LoginRecordResponse(
    val username: String,
    val ip: String,
    val success: Boolean,
    val at: String,
)

@Serializable
data class LibraryUpdateRequest(
    val name: String? = null,
    val type: String? = null,
    val folders: List<String>? = null,
    /** The library's metadata language; an empty string = by the server, omitted = unchanged. */
    val metadataLanguage: String? = null,
    /** The "inbox" folder; an empty string = remove, omitted = unchanged. */
    val inbox: String? = null,
    /** Vault: hidden behind the vault PIN; omitted = unchanged. */
    val vault: Boolean? = null,
)

@Serializable
data class AdminUserResponse(
    val id: Long,
    val username: String,
    val displayName: String,
    val role: String,
    val disabled: Boolean,
    val createdAt: String,
    val lastLoginAt: String?,
)

@Serializable
data class UserCreateRequest(
    val username: String,
    val displayName: String = "",
    val password: String,
    val role: String = "user",
)

@Serializable
data class UserUpdateRequest(
    val displayName: String? = null,
    val role: String? = null,
    val disabled: Boolean? = null,
)

@Serializable
data class PasswordRequest(
    val password: String,
)

@Serializable
data class OwnPasswordRequest(
    val current: String,
    val new: String,
)

@Serializable
data class SettingsRequest(
    val language: String? = null,
    /** The server's metadata language, ISO 639-1. */
    val metadataLanguage: String? = null,
    /** The metadata country (age ratings, release dates), ISO 3166-1. */
    val metadataCountry: String? = null,
)

/** Data for the admin overview the API itself does not know. */
class AdminContext(
    val info: ServerInfo,
    val environment: SetupEnvironment,
    val trustedProxies: List<String>,
    /** Server folders with a label ("config", "cache") whose disks are shown in the overview; media folders are added to them. */
    val storagePaths: List<Pair<String, Path>> = emptyList(),
    /** Actual memory and CPU usage (cgroup, /proc). */
    val resources: ResourceMonitor = ResourceMonitor(),
    /** The task scheduler; null = no scheduled tasks (tests). */
    val tasks: cz.klucon.lumaframe.server.storage.TaskScheduler? = null,
    /** Server events for Server status; null = no log (tests). */
    val events: cz.klucon.lumaframe.server.storage.ServerEventStore? = null,
    /** A newer released version found by the update check; null = none. */
    val update: () -> UpdateResponse? = { null },
    /** Webhooks; null = disabled (tests). */
    val webhooks: WebhookService? = null,
    /** Backup and restore; null = disabled (tests). */
    val backup: BackupContext? = null,
    /** Device capabilities in Devices. */
    val devices: cz.klucon.lumaframe.server.storage.DeviceStore? = null,
    val databaseHealthy: () -> Boolean,
)

internal fun Library.toResponse() = LibraryResponse(id, name, type.code, libraryFolders, type.supported, metadataLanguage, inbox, vault)

fun Route.adminRoutes(
    admin: AdminService,
    auth: AuthService,
    ctx: AdminContext,
    scans: ScanService? = null,
) {
    overviewRoute(admin, auth, ctx)
    serverEventsRoute(auth, ctx)
    playbackReportRoute(auth, ctx)
    ctx.tasks?.let { taskRoutes(it, auth) }
    ctx.webhooks?.let { webhookRoutes(it, auth) }
    ctx.backup?.let { backupRoutes(it, auth) }
    patch("/api/v1/admin/settings") {
        auth.requireAdmin(call) ?: return@patch
        val body = call.receiveOrNull<SettingsRequest>() ?: return@patch
        call
            .guarded {
                body.language?.let(admin::setLanguage)
                admin.metadata.set(body.metadataLanguage, body.metadataCountry)
            }?.let { call.respond(HttpStatusCode.NoContent) }
    }
    get("/api/v1/admin/folders") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val listing =
            call.guarded { ctx.environment.folders.list(call.request.queryParameters["path"], call.request.queryParameters["q"]) }
                ?: return@get
        call.respond(
            listing.toResponse(),
        )
    }
    libraryRoutes(admin, auth, scans)
    userRoutes(admin, auth)
    sessionRoutes(admin, auth, ctx.devices)
}

private fun Route.sessionRoutes(
    admin: AdminService,
    auth: AuthService,
    devices: cz.klucon.lumaframe.server.storage.DeviceStore?,
) {
    get("/api/v1/admin/sessions") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val mine = call.sessionToken()?.let { AuthService.tokenHash(it) }
        val capabilities = runCatching { devices?.all() }.getOrNull().orEmpty()
        call.respond(
            admin.sessions().map {
                AdminSessionResponse(
                    it.id,
                    it.username,
                    it.displayName,
                    it.ip,
                    it.userAgent,
                    it.createdAt.toString(),
                    it.lastSeenAt.toString(),
                    current = mine?.startsWith(it.id) == true,
                    device = capabilities[it.id]?.toResponse(),
                )
            },
        )
    }
    delete("/api/v1/admin/sessions/{id}") {
        auth.requireAdmin(call) ?: return@delete
        val id = call.parameters["id"].orEmpty()
        if (admin.revokeSession(id)) call.respond(HttpStatusCode.NoContent) else call.notFound("The sign-in does not exist", "session")
    }
    get("/api/v1/admin/activity") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(admin.loginHistory().map { LoginRecordResponse(it.username, it.ip, it.success, it.at.toString()) })
    }
}

private fun Route.libraryRoutes(
    admin: AdminService,
    auth: AuthService,
    scans: ScanService?,
) {
    get("/api/v1/admin/libraries") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(admin.libraryList().map { it.toResponse() })
    }
    post("/api/v1/admin/libraries") {
        auth.requireAdmin(call) ?: return@post
        val body = call.receiveOrNull<LibraryRequest>() ?: return@post
        call
            .guarded {
                admin.libraries.add(
                    body.name,
                    body.type,
                    body.folders,
                )
            }?.let {
                scans?.request(it.id) // a new library is scanned right away
                call.respond(HttpStatusCode.Created, it.toResponse())
            }
    }
    libraryPatch(admin, auth, scans)
    delete("/api/v1/admin/libraries/{id}") {
        auth.requireAdmin(call) ?: return@delete
        val id = call.idOrNotFound() ?: return@delete
        if (admin.libraries.remove(id)) call.respond(HttpStatusCode.NoContent) else call.notFound("The library does not exist", "library")
    }
}

private fun Route.userRoutes(
    admin: AdminService,
    auth: AuthService,
) {
    get("/api/v1/admin/users") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(
            admin.listUsers().map {
                AdminUserResponse(
                    it.user.id,
                    it.user.username,
                    it.user.displayName,
                    it.user.role.code,
                    it.user.disabled,
                    it.createdAt.toString(),
                    it.lastLoginAt?.toString(),
                )
            },
        )
    }
    post("/api/v1/admin/users") {
        auth.requireAdmin(call) ?: return@post
        val body = call.receiveOrNull<UserCreateRequest>() ?: return@post
        val role = call.roleOrProblem(body.role) ?: return@post
        call
            .guarded { admin.createUser(body.username, body.displayName, body.password, role) }
            ?.let { call.respond(HttpStatusCode.Created, it.toResponse()) }
    }
    userEditRoutes(admin, auth)
}

private fun Route.userEditRoutes(
    admin: AdminService,
    auth: AuthService,
) {
    patch("/api/v1/admin/users/{id}") {
        val session = auth.requireAdmin(call) ?: return@patch
        val body = call.receiveOrNull<UserUpdateRequest>() ?: return@patch
        val id = call.idOrNotFound() ?: return@patch
        val role = body.role?.let { call.roleOrProblem(it) ?: return@patch }
        val user =
            call.guarded { Optional.ofNullable(admin.updateUser(id, body.displayName, role, body.disabled, session.user.id)) }
                ?: return@patch
        if (user.isPresent) call.respond(user.get().toResponse()) else call.notFound("The user does not exist", "user")
    }
    userAccountRoutes(admin, auth)
}

private fun Route.userAccountRoutes(
    admin: AdminService,
    auth: AuthService,
) {
    post("/api/v1/admin/users/{id}/password") {
        auth.requireAdmin(call) ?: return@post
        val body = call.receiveOrNull<PasswordRequest>() ?: return@post
        val id = call.idOrNotFound() ?: return@post
        val changed = call.guarded { admin.resetPassword(id, body.password) } ?: return@post
        if (changed) call.respond(HttpStatusCode.NoContent) else call.notFound("The user does not exist", "user")
    }
    delete("/api/v1/admin/users/{id}") {
        val session = auth.requireAdmin(call) ?: return@delete
        val id = call.idOrNotFound() ?: return@delete
        val deleted = call.guarded { admin.deleteUser(id, session.user.id) } ?: return@delete
        if (deleted) call.respond(HttpStatusCode.NoContent) else call.notFound("The user does not exist", "user")
    }
}

/** Changing one's own password for every signed-in user. */
fun Route.meRoutes(
    admin: AdminService,
    auth: AuthService,
) {
    post("/api/v1/me/password") {
        val session = auth.requireOwner(call) ?: return@post
        val body = call.receiveOrNull<OwnPasswordRequest>() ?: return@post
        val token = call.sessionToken() ?: return@post
        call
            .guarded { admin.changeOwnPassword(session.user.id, body.current, body.new, token) }
            ?.let { call.respond(HttpStatusCode.NoContent) }
    }
}

internal suspend fun ApplicationCall.idOrNotFound(): Long? =
    parameters["id"]?.toLongOrNull() ?: null.also { notFound("Invalid identifier", "invalid-id") }

private suspend fun ApplicationCall.roleOrProblem(code: String): Role? =
    Role.entries.firstOrNull { it.code == code }
        ?: null.also {
            respondProblem(
                HttpStatusCode.UnprocessableEntity,
                "invalid-account",
                "Unknown role '$code'",
                "role",
                mapOf(
                    "role" to code,
                ),
            )
        }

internal suspend fun ApplicationCall.notFound(
    title: String,
    reason: String? = null,
) = respondProblem(HttpStatusCode.NotFound, "not-found", title, reason)
