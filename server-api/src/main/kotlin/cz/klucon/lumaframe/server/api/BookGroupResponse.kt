/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.storage.BookQueries
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable

/** A book author or series: count and the tile cover (the first book with an image). */
@Serializable
data class BookGroupResponse(
    val name: String,
    val count: Int,
    val image: String?,
)

/**
 * E-books by authors and series: `/books/authors`, `/books/series` and the books of one author or series
 * (`/books?author=…` or `/books?series=…`, series in order).
 */
internal fun Route.bookRoutes(
    books: BookQueries?,
    profiles: ProfileService,
    auth: AuthService,
) {
    if (books == null) return
    get("/api/v1/libraries/{id}/books/{group}") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it in visible }
        if (id == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The library does not exist", "library")
        val groups =
            when (call.parameters["group"]) {
                "authors" -> books.authors(id)
                "series" -> books.series(id)
                else -> return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "Unknown grouping", "group")
            }
        call.respond(groups.map { g -> BookGroupResponse(g.name, g.count, g.coverItemId?.let { imageUrl(it, "poster") }) })
    }
    get("/api/v1/libraries/{id}/books") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it in visible }
        if (id == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The library does not exist", "library")
        val q = call.request.queryParameters
        val author = q["author"]?.takeIf { it.isNotBlank() }
        val series = q["series"]?.takeIf { it.isNotBlank() }
        val items =
            when {
                author != null -> books.byAuthor(id, author)
                series != null -> books.bySeries(id, series)
                else -> return@get call.respondProblem(HttpStatusCode.BadRequest, "invalid", "The author or series is missing", "author")
            }
        call.respond(items.map { it.toResponse() })
    }
}
