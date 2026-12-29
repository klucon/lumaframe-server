/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.library.BookPart
import cz.klucon.lumaframe.server.library.BookReader
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import java.nio.file.Files
import java.nio.file.Path

/**
 * A book part is shown in the reader's frame: no scripts, no outside requests, only the book's own pictures, styles
 * and fonts. The reader frame may read it (same origin) to apply the reader's font size and colours.
 */
private const val PART_POLICY =
    "default-src 'none'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; font-src 'self' data:; media-src 'self'; " +
        "frame-ancestors 'self'; sandbox allow-same-origin"

/** The reader of e-books and comics: the server opens the archive, the client shows chapters or pages. */
fun Route.bookRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/files/{id}/book") {
        val file = call.bookFile(catalog, profiles, auth) ?: return@get
        val contents =
            BookReader.contents(file)
                ?: return@get call.respondProblem(
                    HttpStatusCode.UnprocessableEntity,
                    "book-unreadable",
                    "The book cannot be opened",
                    "file",
                )
        val toc = contents.toc.map { BookTocResponse(it.title, it.chapter, it.anchor, it.level) }
        call.respond(BookContentsResponse(contents.format, contents.chapters, contents.pages, contents.rightToLeft, toc))
    }
    get("/api/v1/files/{id}/book/page/{page}") {
        val file = call.bookFile(catalog, profiles, auth) ?: return@get
        val page = call.parameters["page"]?.toIntOrNull()?.takeIf { it >= 0 }
        call.respondPart(page?.let { BookReader.cbzPage(file, it) })
    }
    get("/api/v1/files/{id}/book/part/{path...}") {
        val file = call.bookFile(catalog, profiles, auth) ?: return@get
        val name =
            call.parameters
                .getAll("path")
                .orEmpty()
                .joinToString("/")
        call.response.header("Content-Security-Policy", PART_POLICY)
        call.respondPart(BookReader.epubPart(file, name))
    }
}

private suspend fun ApplicationCall.respondPart(part: BookPart?) {
    if (part == null) return respondProblem(HttpStatusCode.NotFound, "not-found", "The page does not exist", "page")
    response.header(HttpHeaders.CacheControl, "private, max-age=86400")
    response.header("X-Content-Type-Options", "nosniff")
    respondBytes(part.bytes, ContentType.parse(part.contentType))
}

/** The book file visible to the session; otherwise it answers and returns null. */
private suspend fun ApplicationCall.bookFile(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
): Path? {
    val session = auth.sessionOf(this)
    if (session == null) {
        respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        return null
    }
    val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
    val file =
        parameters["id"]
            ?.toLongOrNull()
            ?.let { catalog.queries.filePath(it) }
            ?.takeIf { it.first in visible && BookReader.readable(it.second) }
            ?.let { Path.of(it.second) }
            ?.takeIf { Files.isRegularFile(it) }
    if (file == null) respondProblem(HttpStatusCode.NotFound, "not-found", "The book does not exist", "file")
    return file
}
