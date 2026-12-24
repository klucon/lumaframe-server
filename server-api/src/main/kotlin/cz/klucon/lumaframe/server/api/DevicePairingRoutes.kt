/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.DevicePairing
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable

@Serializable
data class DeviceStartRequest(
    val device: String? = null,
)

@Serializable
data class DeviceStartResponse(
    val deviceCode: String,
    val userCode: String,
    val verificationPath: String,
    val expiresIn: Long,
    val interval: Int,
)

@Serializable
data class DeviceTokenRequest(
    val deviceCode: String,
)

@Serializable
data class DeviceApproveRequest(
    val code: String,
)

/**
 * Device pairing with a code. The app: `POST /auth/device` → shows `userCode` (and later a QR with `verificationPath`),
 * then every `interval` s `POST /auth/device/token` (202 waiting, 200 token, 410 expired). The user: on the web
 * `#/pair` confirms the code (`POST /auth/device/approve` in their session).
 */
fun Route.devicePairingRoutes(
    auth: AuthService,
    pairing: DevicePairing,
    context: RequestContext,
) {
    post("/api/v1/auth/device") {
        val body = runCatching { call.receive<DeviceStartRequest>() }.getOrNull()
        val device =
            body
                ?.device
                ?.trim()
                ?.take(MAX_DEVICE_NAME)
                ?.takeIf { it.isNotEmpty() } ?: call.request.header(HttpHeaders.UserAgent)
        val pending = pairing.start(device, context.clientIp(call))
        if (pending == null) {
            call.respondProblem(
                HttpStatusCode.TooManyRequests,
                "too-many-pairings",
                "Too many pairings in progress, try again in a moment",
            )
        } else {
            call.respond(
                DeviceStartResponse(
                    pending.deviceCode,
                    pending.userCode,
                    "/#/pair?code=${pending.userCode}",
                    pairing.lifetime.seconds,
                    POLL_INTERVAL,
                ),
            )
        }
    }
    post("/api/v1/auth/device/token") {
        val body = runCatching { call.receive<DeviceTokenRequest>() }.getOrNull()
        val poll = body?.let { pairing.poll(it.deviceCode, context.clientIp(call)) } ?: DevicePairing.Poll.Expired
        when (poll) {
            DevicePairing.Poll.Waiting -> call.respond(HttpStatusCode.Accepted)
            DevicePairing.Poll.Expired ->
                call.respondProblem(HttpStatusCode.Gone, "pairing-expired", "The code expired or was already used; start pairing again")
            is DevicePairing.Poll.Ready -> call.respond(TokenResponse(poll.session.token, poll.session.user.toResponse()))
        }
    }
    post("/api/v1/auth/device/approve") {
        // A new device gets a main profile session, so a restricted profile must not approve it.
        val session = auth.requireOwner(call) ?: return@post
        val body = runCatching { call.receive<DeviceApproveRequest>() }.getOrNull()
        when (body?.let { pairing.approve(it.code, session.user, context.clientIp(call)) } ?: DevicePairing.Approval.NOT_FOUND) {
            DevicePairing.Approval.OK -> call.respond(HttpStatusCode.NoContent)
            DevicePairing.Approval.NOT_FOUND ->
                call.respondProblem(
                    HttpStatusCode.NotFound,
                    "pairing-not-found",
                    "The code is not valid – check it, or start again on the device",
                )
            DevicePairing.Approval.TOO_MANY_ATTEMPTS ->
                call.respondProblem(
                    HttpStatusCode.TooManyRequests,
                    "too-many-attempts",
                    "Too many failed attempts, try again later",
                )
        }
    }
}

private const val MAX_DEVICE_NAME = 120
private const val POLL_INTERVAL = 5
