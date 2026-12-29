/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.storage.PhoneBackupStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.nio.file.Path

@Serializable
data class PhoneBackupLibraryResponse(
    val id: Long,
    val name: String,
)

@Serializable
data class PhoneBackupInfoResponse(
    /** Photo libraries the user may back up into. */
    val libraries: List<PhoneBackupLibraryResponse>,
    val count: Int,
    val lastAt: String?,
)

@Serializable
data class PhoneBackupCheckRequest(
    val hashes: List<String>,
)

@Serializable
data class PhoneBackupCheckResponse(
    val missing: List<String>,
)

@Serializable
data class PhoneBackupUploadResponse(
    /** false = the user already had the same content on the server. */
    val stored: Boolean,
)

private const val MAX_CHECK = 500
private const val MAX_FILE_BYTES = 8L * 1024 * 1024 * 1024
private val SHA256 = Regex("[0-9a-f]{64}")

/** Photo libraries for backups: visible, not a vault, with a folder. */
private fun List<Library>.backupTargets() = filter { it.type == LibraryType.PHOTOS && !it.vault && it.folders.isNotEmpty() }

/** The root of backups in a library: the inbox folder, else `<first folder>/Phone backup`. */
private fun Library.backupRoot(): Path = inbox?.let(Path::of) ?: Path.of(libraryFolders.first()).resolve("Phone backup")

/**
 * Photo backup from phones: the mobile app sends hashes of new photos and videos, the server
 * says which it does not have yet, and the app uploads them into a photo library – into the inbox folder, else
 * `Phone backup`, then `<user>/<year>/<month>`. Folder watching adds them to the library.
 */
internal fun Route.phoneBackupRoutes(
    store: PhoneBackupStore,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/photo-backup") {
        val session = auth.sessionOf(call) ?: return@get call.unauthorized()
        val stats = store.stats(session.user.id)
        val targets = profiles.visibleLibraries(session).backupTargets().map { PhoneBackupLibraryResponse(it.id, it.name) }
        call.respond(PhoneBackupInfoResponse(targets, stats.count, stats.lastAt?.toString()))
    }
    post("/api/v1/photo-backup/check") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val body = call.receiveOrNull<PhoneBackupCheckRequest>() ?: return@post
        val hashes = body.hashes.map { it.lowercase() }.distinct()
        if (hashes.size > MAX_CHECK || !hashes.all(SHA256::matches)) {
            return@post call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "At most $MAX_CHECK SHA-256 hashes", "hashes")
        }
        val existing = store.existing(session.user.id, hashes)
        call.respond(PhoneBackupCheckResponse(hashes.filter { it !in existing }))
    }
    put("/api/v1/photo-backup/{library}") { call.uploadPhoto(store, profiles, auth) }
}

private suspend fun ApplicationCall.uploadPhoto(
    store: PhoneBackupStore,
    profiles: ProfileService,
    auth: AuthService,
) {
    val session = auth.requireSessionWithCsrf(this) ?: return
    val library =
        parameters["library"]?.toLongOrNull()?.let { id ->
            profiles.visibleLibraries(session).backupTargets().firstOrNull {
                it.id ==
                    id
            }
        }
    val name = PhoneBackupFiles.safeName(request.queryParameters["name"])
    val sha = request.headers["X-Lumaframe-Sha256"]?.lowercase()?.takeIf(SHA256::matches)
    val taken = request.queryParameters["taken"]?.toLongOrNull()?.takeIf { it > 0 }
    when {
        library == null -> respondProblem(HttpStatusCode.NotFound, "not-found", "The photo library does not exist", "library")
        name == null || sha == null ->
            respondProblem(
                HttpStatusCode.BadRequest,
                "invalid-request",
                "A photo or video name and its SHA-256",
                "file",
            )
        sha in store.existing(session.user.id, listOf(sha)) -> respond(PhoneBackupUploadResponse(false))
        else -> {
            val folder = PhoneBackupFiles.folder(library.backupRoot(), session.user.username, taken)
            val stored =
                withContext(Dispatchers.IO) {
                    runCatching { receiveChannel().toInputStream().use { PhoneBackupFiles.store(it, folder, name, sha, MAX_FILE_BYTES) } }
                }
            val file = stored.getOrNull()
            when {
                stored.isFailure ->
                    respondProblem(
                        HttpStatusCode.InsufficientStorage,
                        "not-writable",
                        "The library folder cannot be written",
                        "folder",
                    )
                file == null ->
                    respondProblem(
                        HttpStatusCode.BadRequest,
                        "invalid-request",
                        "The content does not match the SHA-256",
                        "file",
                    )
                else -> {
                    val added = store.add(session.user.id, library.id, sha, file.first.toString(), file.second)
                    respond(if (added) HttpStatusCode.Created else HttpStatusCode.OK, PhoneBackupUploadResponse(added))
                }
            }
        }
    }
}
