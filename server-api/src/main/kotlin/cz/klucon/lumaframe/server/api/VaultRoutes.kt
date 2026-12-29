/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.InvalidProfileException
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.auth.VaultUnlock
import cz.klucon.lumaframe.server.auth.vaultAvailable
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** The vault state of the session. */
@Serializable
data class VaultResponse(
    /** The session could unlock a vault: it has access to a vault library and the PIN is set. */
    val available: Boolean,
    /** Vault libraries are visible now. */
    val unlocked: Boolean,
)

@Serializable
data class VaultUnlockRequest(
    val pin: String,
)

/** The administrator sets the vault PIN; null or empty = remove it. */
@Serializable
data class VaultPinRequest(
    val pin: String? = null,
)

/** Vault: libraries hidden behind a PIN until the session unlocks them. */
internal fun Route.vaultRoutes(
    profiles: ProfileService,
    auth: AuthService,
) {
    val vault = profiles.vault
    get("/api/v1/vault") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val state = withContext(Dispatchers.IO) { VaultResponse(profiles.vaultAvailable(session), vault.isUnlocked(session)) }
        call.respond(state)
    }
    post("/api/v1/vault/unlock") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val pin = runCatching { call.receive<VaultUnlockRequest>() }.getOrNull()?.pin.orEmpty()
        when (withContext(Dispatchers.IO) { vault.unlock(session, pin) }) {
            VaultUnlock.OK -> call.respond(HttpStatusCode.NoContent)
            VaultUnlock.WRONG_PIN -> call.respondProblem(HttpStatusCode.Forbidden, "wrong-pin", "The PIN is not correct", "pin")
            VaultUnlock.TOO_MANY_ATTEMPTS ->
                call.respondProblem(HttpStatusCode.TooManyRequests, "too-many-attempts", "Too many wrong PINs, try again later", "pin")
            VaultUnlock.NO_PIN -> call.respondProblem(HttpStatusCode.NotFound, "not-found", "The vault has no PIN", "vault")
        }
    }
    post("/api/v1/vault/lock") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        vault.lock(session)
        call.respond(HttpStatusCode.NoContent)
    }
    put("/api/v1/admin/vault") {
        auth.requireAdmin(call) ?: return@put
        val body = runCatching { call.receive<VaultPinRequest>() }.getOrNull() ?: VaultPinRequest()
        try {
            withContext(Dispatchers.IO) { vault.setPin(body.pin?.trim()) }
            call.respond(HttpStatusCode.NoContent)
        } catch (e: InvalidProfileException) {
            call.respondProblem(HttpStatusCode.BadRequest, "invalid-pin", e.message ?: "Invalid PIN", e.reason)
        }
    }
}
