/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.auth.SwitchResult
import cz.klucon.lumaframe.server.domain.LibraryAccess
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.domain.Profile
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.library.ScanService
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable

@Serializable
data class AccessDto(
    val allLibraries: Boolean = true,
    val libraryIds: List<Long> = emptyList(),
)

@Serializable
data class ProfileResponse(
    val id: Long,
    val name: String,
    val hasPin: Boolean,
    /** A kids profile: only selected libraries, leaving it always with a PIN. */
    val child: Boolean,
    /** Only for the main profile (profile management); a restricted profile sees only names. */
    val access: AccessDto? = null,
)

@Serializable
data class ProfilesResponse(
    val owner: OwnerResponse,
    val currentProfileId: Long?,
    val profiles: List<ProfileResponse>,
)

@Serializable
data class OwnerResponse(
    val name: String,
    val hasPin: Boolean,
)

@Serializable
data class ProfileCreateRequest(
    val name: String,
    val pin: String? = null,
    val access: AccessDto = AccessDto(),
    /** null = a regular profile. */
    val child: Boolean? = null,
)

@Serializable
data class ProfileUpdateRequest(
    val name: String? = null,
    /** null = unchanged, "" = remove the PIN. */
    val pin: String? = null,
    val access: AccessDto? = null,
    val child: Boolean? = null,
)

@Serializable
data class PinRequest(
    val pin: String? = null,
)

@Serializable
data class SwitchRequest(
    /** null = the main profile. */
    val profileId: Long? = null,
    val pin: String? = null,
)

private fun AccessDto.toAccess() = LibraryAccess(allLibraries, libraryIds.toSet())

private fun LibraryAccess.toDto() = AccessDto(all, libraryIds.sorted())

private fun Profile.toResponse(withAccess: Boolean) =
    ProfileResponse(id, name, hasPin, child, if (withAccess) AccessDto(allLibraries, libraryIds.sorted()) else null)

/** A main profile session (account and profile management); a restricted profile gets 403. */
internal suspend fun AuthService.requireOwner(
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
    if (session != null && !session.isOwner) {
        call.respondProblem(
            HttpStatusCode.Forbidden,
            "profile-restricted",
            "Not possible in a restricted profile; switch to the main profile",
        )
        return null
    }
    return session
}

fun Route.profileRoutes(
    profiles: ProfileService,
    auth: AuthService,
    context: RequestContext,
    scans: ScanService? = null,
    extensions: ExtensionRegistry? = null,
) {
    get("/api/v1/libraries") {
        val session = auth.sessionOf(call)
        if (session == null) {
            call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
            return@get
        }
        val counts = scans?.counts().orEmpty()
        val latest = scans?.latest().orEmpty()
        // The Radio library appears with the first enabled radio add-on and is left out while none is enabled.
        val radio = extensions?.hasRadio() == true
        if (radio) profiles.radio.ensure()
        call.respond(
            profiles.visibleLibraries(session).filter { radio || it.type != LibraryType.RADIO }.map {
                LibraryCardResponse(
                    it.id,
                    it.name,
                    it.type.code,
                    it.libraryFolders,
                    counts[it.id].toResponse(),
                    latest[it.id]?.toResponse(),
                    it.type.supported,
                )
            },
        )
    }
    profileManagement(profiles, auth)
    preferenceRoutes(profiles, auth)
    profileUpdate(profiles, auth)
    profileSwitch(profiles, auth, context)
    accountAccess(profiles, auth)
    extensions?.let { externalVideoRoutes(it, auth, profiles) }
}

private fun Route.profileManagement(
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/me/profiles") {
        val session = auth.sessionOf(call)
        if (session == null) {
            call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
            return@get
        }
        val userId = session.user.id
        call.respond(
            ProfilesResponse(
                OwnerResponse(session.user.displayName, profiles.accountHasPin(userId)),
                session.profileId,
                profiles.profiles(session).map { it.toResponse(withAccess = session.isOwner) },
            ),
        )
    }
    post("/api/v1/me/profiles") {
        val session = auth.requireOwner(call) ?: return@post
        val body = call.receiveOrNull<ProfileCreateRequest>() ?: return@post
        call
            .guarded { profiles.create(session.user, body.name, body.pin, body.access.toAccess(), body.child == true) }
            ?.let { call.respond(HttpStatusCode.Created, it.toResponse(withAccess = true)) }
    }
    delete("/api/v1/me/profiles/{id}") {
        val session = auth.requireOwner(call) ?: return@delete
        val id = call.parameters["id"]?.toLongOrNull()
        if (id != null && profiles.delete(session.user.id, id)) {
            call.respond(HttpStatusCode.NoContent)
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The profile does not exist", "profile")
        }
    }
    put("/api/v1/me/pin") {
        val session = auth.requireOwner(call) ?: return@put
        val body = call.receiveOrNull<PinRequest>() ?: return@put
        call.guarded { profiles.setAccountPin(session.user.id, body.pin) }?.let { call.respond(HttpStatusCode.NoContent) }
    }
}

private fun Route.profileUpdate(
    profiles: ProfileService,
    auth: AuthService,
) {
    patch("/api/v1/me/profiles/{id}") {
        val session = auth.requireOwner(call) ?: return@patch
        val id = call.parameters["id"]?.toLongOrNull()
        val body = call.receiveOrNull<ProfileUpdateRequest>() ?: return@patch
        val updated =
            call.guarded {
                id?.let {
                    profiles.update(
                        session.user,
                        it,
                        body.name,
                        body.pin,
                        body.access?.toAccess(),
                        body.child,
                    )
                }
            }
        if (updated != null) {
            call.respond(updated.toResponse(withAccess = true))
        } else if (call.response.status() == null) {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The profile does not exist", "profile")
        }
    }
}

private fun Route.profileSwitch(
    profiles: ProfileService,
    auth: AuthService,
    context: RequestContext,
) {
    post("/api/v1/me/profile") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val body = call.receiveOrNull<SwitchRequest>() ?: return@post
        val token = call.sessionToken() ?: return@post
        when (profiles.switch(session, AuthService.tokenHash(token), body.profileId, body.pin, context.clientIp(call))) {
            SwitchResult.OK -> call.respond(HttpStatusCode.NoContent)
            SwitchResult.NOT_FOUND -> call.respondProblem(HttpStatusCode.NotFound, "not-found", "The profile does not exist", "profile")
            SwitchResult.WRONG_PIN -> call.respondProblem(HttpStatusCode.Forbidden, "wrong-pin", "Incorrect PIN")
            SwitchResult.TOO_MANY_ATTEMPTS ->
                call.respondProblem(HttpStatusCode.TooManyRequests, "too-many-attempts", "Too many attempts, try again later")
        }
    }
}

private fun Route.accountAccess(
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/admin/users/{id}/libraries") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val id =
            call.parameters["id"]?.toLongOrNull()
                ?: return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "Invalid identifier", "invalid-id")
        call.respond(profiles.storedAccountAccess(id).toDto())
    }
    put("/api/v1/admin/users/{id}/libraries") {
        auth.requireAdmin(call) ?: return@put
        val id = call.parameters["id"]?.toLongOrNull()
        val body = call.receiveOrNull<AccessDto>() ?: return@put
        if (id != null && profiles.setAccountAccess(id, body.toAccess())) {
            call.respond(HttpStatusCode.NoContent)
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The user does not exist", "user")
        }
    }
}

/** An enabled internet radio add-on (big test 28. 12.). */
private fun ExtensionRegistry.hasRadio() = list().any { it.enabled && it.manifest.radio && external(it.manifest.id) != null }
