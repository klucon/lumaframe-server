/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.storage.RandomQueries
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

/** Random library titles (the home page intro, the library tile image). */
internal fun Route.randomRoutes(
    random: RandomQueries,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/libraries/{id}/random") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it in visible }
        if (id == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The library does not exist", "library")
        val q = call.request.queryParameters
        val limit = (q["limit"]?.toIntOrNull() ?: 1).coerceIn(1, MAX_RANDOM)
        call.respond(random.random(id, limit, q["backdrop"] == "1").map { it.toResponse() })
    }
}

private const val MAX_RANDOM = 30
