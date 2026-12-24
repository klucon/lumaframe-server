/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.extensions.LibraryCheck
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class CheckFindingResponse(
    /** The finding kind (health check and the new Media manager checks). */
    val code: String,
    /** The finding key for "ignore". */
    val key: String,
    val itemId: Long?,
    val title: String?,
    val path: String?,
    /**
     * Detail by kind; for missing episodes "S02|missing|aired|E1,E2…" (an empty list = the whole season).
     */
    val detail: String?,
    /** Related items (the second copy of a duplicate). */
    val related: List<Long>,
    val ignored: Boolean,
)

@Serializable
data class CheckResponse(
    val findings: List<CheckFindingResponse>,
    /** Counts of non-ignored findings by kind. */
    val counts: Map<String, Int>,
)

@Serializable
data class CheckIgnoreRequest(
    val code: String,
    val key: String,
    val ignored: Boolean,
)

/** The Media manager: library check and ignoring findings. */
internal fun Route.checkRoutes(
    check: LibraryCheck,
    auth: AuthService,
) {
    get("/api/v1/admin/media-manager/libraries/{id}/check") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()
        val refresh = call.request.queryParameters["refresh"] == "1"
        val report = id?.let { withContext(Dispatchers.IO) { check.run(it, refresh) } }
        if (report == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The library does not exist", "library")
        call.respond(
            CheckResponse(
                report.findings.map { (f, ignored) ->
                    CheckFindingResponse(f.code, f.key, f.itemId, f.title, f.path, f.detail, f.related, ignored)
                },
                report.findings
                    .filterNot { it.second }
                    .groupingBy { it.first.code }
                    .eachCount(),
            ),
        )
    }
    put("/api/v1/admin/media-manager/libraries/{id}/ignore") {
        auth.requireAdmin(call) ?: return@put
        val id = call.parameters["id"]?.toLongOrNull() ?: return@put call.respond(HttpStatusCode.NotFound)
        val body = call.receiveOrNull<CheckIgnoreRequest>() ?: return@put
        withContext(Dispatchers.IO) { check.ignore(id, body.code, body.key, body.ignored) }
        call.respond(HttpStatusCode.NoContent)
    }
}
