/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable

/** Quick jump (big test 27. 12.): a first letter, the position of its first title in the list by title, the count. */
@Serializable
data class LibraryLetterResponse(
    val letter: String,
    val first: Int,
    val count: Int,
)

/** The letters of the quick jump on the right of a library list (like Emby or Jellyfin), for the same kind and genre. */
internal fun Route.lettersRoute(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/libraries/{id}/letters") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it in visible }
        if (id == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The library does not exist", "library")
        val q = call.request.queryParameters
        val kinds =
            q["kind"]
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it in TOP_KINDS }
                ?.toSet()
                ?.takeIf { it.isNotEmpty() }
        val letters = catalog.queries.letters(id, kinds, q["genre"]?.takeIf { it.isNotBlank() })
        call.respond(letters.map { LibraryLetterResponse(it.letter, it.first, it.count) })
    }
}
