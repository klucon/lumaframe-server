/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** An API error in the RFC 9457 format (application/problem+json); `type` is a URN not tied to a domain, `code` a machine-readable code. */
@Serializable
data class Problem(
    val type: String,
    val title: String,
    val status: Int,
    val code: String,
    /** A more precise reason (for example library, password-too-short) – the client translates the message by code and reason. */
    val reason: String? = null,
    /** Values for the message (for example min = 8). */
    val params: Map<String, String> = emptyMap(),
)

private val problemJson = Json { encodeDefaults = true }

suspend fun ApplicationCall.respondProblem(
    status: HttpStatusCode,
    code: String,
    title: String,
    reason: String? = null,
    params: Map<String, String> = emptyMap(),
) {
    val body =
        problemJson.encodeToString(
            Problem.serializer(),
            Problem("urn:lumaframe:problem:$code", title, status.value, code, reason, params),
        )
    respondText(body, ContentType("application", "problem+json"), status)
}
