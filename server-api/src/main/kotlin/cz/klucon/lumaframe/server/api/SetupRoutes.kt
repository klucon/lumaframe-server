/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.InvalidAccountException
import cz.klucon.lumaframe.server.auth.InvalidLibraryException
import cz.klucon.lumaframe.server.auth.InvalidProfileException
import cz.klucon.lumaframe.server.auth.InvalidSetupCodeException
import cz.klucon.lumaframe.server.auth.SelfLockoutException
import cz.klucon.lumaframe.server.auth.SetupClosedException
import cz.klucon.lumaframe.server.auth.SetupService
import cz.klucon.lumaframe.server.auth.WrongPasswordException
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.library.ScanService
import cz.klucon.lumaframe.server.platform.FolderBrowser
import cz.klucon.lumaframe.server.platform.FolderListing
import cz.klucon.lumaframe.server.platform.FolderNotAllowedException
import cz.klucon.lumaframe.server.platform.HostEnvironment
import cz.klucon.lumaframe.server.storage.LastAdminException
import cz.klucon.lumaframe.server.storage.LibraryConflictException
import cz.klucon.lumaframe.server.storage.ProfileNameTakenException
import cz.klucon.lumaframe.server.storage.UsernameTakenException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable

@Serializable
data class SetupStatusResponse(
    val completed: Boolean,
    val hasAdmin: Boolean,
    val language: String,
)

@Serializable
data class LanguageRequest(
    val language: String,
)

@Serializable
data class AdminRequest(
    val username: String,
    val displayName: String = "",
    val password: String,
    val setupCode: String = "",
)

@Serializable
data class LibraryRequest(
    val name: String,
    val type: String,
    val folders: List<String>,
)

@Serializable
data class LibraryResponse(
    val id: Long,
    val name: String,
    val type: String,
    val folders: List<String>,
    /** A library type the scanner cannot load yet. */
    val supported: Boolean,
    /** The library's metadata language; null = by the server. */
    val metadataLanguage: String?,
    /** The "inbox" folder; null = the library has none. */
    val inbox: String? = null,
    /** Vault: hidden behind the vault PIN. */
    val vault: Boolean = false,
)

@Serializable
data class EnvironmentResponse(
    val port: Int,
    val bindAddress: String,
    val publicUrl: String?,
    val networkAddresses: List<String>,
    val renderNodes: List<String>,
    val nvidia: Boolean,
    /** The server runs in a container: it does not know its home network address, the port mapping in docker-compose.yml applies. */
    val inContainer: Boolean,
)

/** Data for the "remote access and HW acceleration" step; detected on every request. */
class SetupEnvironment(
    val port: Int,
    val bindAddress: String,
    val publicUrl: String?,
    val folders: FolderBrowser,
    val detect: () -> HostEnvironment = { HostEnvironment.detect() },
)

@Serializable
data class FolderEntryResponse(
    val name: String,
    val path: String,
    val readable: Boolean,
)

@Serializable
data class FolderListingResponse(
    val path: String?,
    val parent: String?,
    val folders: List<FolderEntryResponse>,
    /** The number of subfolders matching the search; at most 500 of them are returned. */
    val total: Int,
)

internal fun FolderListing.toResponse() =
    FolderListingResponse(path, parent, folders.map { FolderEntryResponse(it.name, it.path, it.readable) }, total)

fun Route.setupRoutes(
    setup: SetupService,
    auth: AuthService,
    context: RequestContext,
    environment: SetupEnvironment,
    scans: ScanService? = null,
) {
    get("/api/v1/setup/status") {
        val s = setup.status()
        call.respond(SetupStatusResponse(s.completed, s.hasAdmin, s.language))
    }
    post("/api/v1/setup/language") {
        // Anyone may choose the language only before the administrator is created; afterwards only administrators.
        if (setup.status().hasAdmin && auth.requireAdmin(call) == null) return@post
        val body = call.receiveOrNull<LanguageRequest>() ?: return@post
        call.guarded { setup.setLanguage(body.language) }?.let { call.respond(HttpStatusCode.NoContent) }
    }
    post("/api/v1/setup/admin") {
        val body = call.receiveOrNull<AdminRequest>() ?: return@post
        val result =
            call.guarded {
                setup.createAdmin(
                    body.username,
                    body.displayName,
                    body.password,
                    context.clientIp(call),
                    call.request.header(HttpHeaders.UserAgent),
                    body.setupCode,
                )
            } ?: return@post
        call.setSessionCookie(sessionCookie(result.token, context.isHttps(call)))
        call.respond(HttpStatusCode.Created, SessionResponse(result.user.toResponse(), result.csrfToken))
    }
    setupAdminRoutes(setup, auth, environment)
    setupCompleteRoute(setup, auth, scans)
}

/** Wizard steps only a signed-in administrator may run: environment, folders, libraries, finishing. */
private fun Route.setupAdminRoutes(
    setup: SetupService,
    auth: AuthService,
    environment: SetupEnvironment,
) {
    get("/api/v1/setup/environment") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val host = environment.detect()
        call.respond(
            EnvironmentResponse(
                environment.port,
                environment.bindAddress,
                environment.publicUrl,
                host.networkAddresses,
                host.renderNodes,
                host.nvidia,
                host.inContainer,
            ),
        )
    }
    // Folder selection for a library: without a parameter the mounted folders (Docker volumes, disks), otherwise the folder contents.
    get("/api/v1/setup/folders") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val listing =
            call.guarded { environment.folders.list(call.request.queryParameters["path"], call.request.queryParameters["q"]) } ?: return@get
        call.respond(
            listing.toResponse(),
        )
    }
    get("/api/v1/setup/libraries") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(setup.libraries().map { it.toResponse() })
    }
    post("/api/v1/setup/libraries") {
        auth.requireAdmin(call) ?: return@post
        val body = call.receiveOrNull<LibraryRequest>() ?: return@post
        call.guarded { setup.addLibrary(body.name, body.type, body.folders) }?.let { call.respond(HttpStatusCode.Created, it.toResponse()) }
    }
    delete("/api/v1/setup/libraries/{id}") {
        auth.requireAdmin(call) ?: return@delete
        val id = call.parameters["id"]?.toLongOrNull()
        val removed = id != null && (call.guarded { setup.removeLibrary(id) } ?: return@delete)
        if (removed) {
            call.respond(HttpStatusCode.NoContent)
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The library does not exist", "library")
        }
    }
}

private fun Route.setupCompleteRoute(
    setup: SetupService,
    auth: AuthService,
    scans: ScanService?,
) {
    post("/api/v1/setup/complete") {
        auth.requireAdmin(call) ?: return@post
        call.guarded { setup.complete() }?.let {
            // after the wizard finishes all libraries are scanned
            scans?.let { s -> setup.libraries().forEach { lib -> s.request(lib.id) } }
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

/** A signed-in administrator; for modifying requests also with a CSRF token. On error it answers itself and returns null. */
internal suspend fun AuthService.requireAdmin(
    call: ApplicationCall,
    csrf: Boolean = true,
): AuthenticatedSession? {
    val session =
        if (csrf) {
            requireSessionWithCsrf(call)
        } else {
            sessionOf(call).also {
                if (it ==
                    null
                ) {
                    call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
                }
            }
        }
    val problem =
        when {
            session == null -> null
            session.user.role != Role.ADMIN -> "forbidden" to "Only an administrator may perform this step"
            // A restricted profile must not manage the server, even if the account belongs to an administrator.
            !session.isOwner -> "profile-restricted" to "Not possible in a restricted profile; switch to the main profile"
            else -> null
        }
    problem?.let { call.respondProblem(HttpStatusCode.Forbidden, it.first, it.second) }
    return session.takeIf { problem == null }
}

internal suspend inline fun <reified T : Any> ApplicationCall.receiveOrNull(): T? =
    runCatching { receive<T>() }.getOrNull()
        ?: null.also { respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Invalid request content", "bad-body") }

/** Converts wizard errors to RFC 9457 responses; on error returns null. */
internal suspend fun <T> ApplicationCall.guarded(block: () -> T): T? =
    try {
        block()
    } catch (e: IllegalArgumentException) {
        respondSetupError(e)
    } catch (e: IllegalStateException) {
        respondSetupError(e)
    }

/** Errors of profiles and one's own account (separated to keep the mapping readable). */
private fun profileError(e: RuntimeException): Pair<HttpStatusCode, String>? =
    when (e) {
        is InvalidProfileException -> HttpStatusCode.UnprocessableEntity to "invalid-profile"
        is ProfileNameTakenException -> HttpStatusCode.Conflict to "profile-taken"
        is SelfLockoutException -> HttpStatusCode.Conflict to "self-lockout"
        else -> null
    }

private suspend fun ApplicationCall.respondSetupError(e: RuntimeException): Nothing? {
    val (status, code) =
        profileError(e) ?: when (e) {
            is InvalidSetupCodeException ->
                if (e.tooManyAttempts) {
                    HttpStatusCode.TooManyRequests to "too-many-attempts"
                } else {
                    HttpStatusCode.Forbidden to
                        "invalid-setup-code"
                }
            is SetupClosedException -> HttpStatusCode.Conflict to "setup-closed"
            is LastAdminException -> HttpStatusCode.Conflict to "last-admin"
            is WrongPasswordException -> HttpStatusCode.Forbidden to "wrong-password"
            is UsernameTakenException -> HttpStatusCode.Conflict to "username-taken"
            is LibraryConflictException -> HttpStatusCode.Conflict to "library-conflict"
            is InvalidAccountException -> HttpStatusCode.UnprocessableEntity to "invalid-account"
            is InvalidLibraryException -> HttpStatusCode.UnprocessableEntity to "invalid-library"
            is FolderNotAllowedException -> HttpStatusCode.UnprocessableEntity to "folder-not-allowed"
            else -> throw e // an unexpected error is not masked
        }
    val (reason, params) = reasonOf(e)
    respondProblem(status, code, e.message ?: code, reason, params)
    return null
}

/** The message reason and parameters from a validation exception. */
private fun reasonOf(e: RuntimeException): Pair<String?, Map<String, String>> =
    when (e) {
        is InvalidAccountException -> e.reason to e.params
        is InvalidLibraryException -> e.reason to e.params
        is InvalidProfileException -> e.reason to e.params
        is SetupClosedException -> e.reason to emptyMap()
        is FolderNotAllowedException -> null to mapOf("path" to e.path)
        else -> null to emptyMap()
    }
