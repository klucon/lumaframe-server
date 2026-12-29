/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.library.LocalTrailers
import cz.klucon.lumaframe.server.storage.RandomQueries
import io.ktor.http.HttpStatusCode
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** A trailer before the film in cinema mode. */
@Serializable
data class TrailerResponse(
    val item: ItemSummaryResponse,
    /** Stream of the trailer file (supports Range). */
    val url: String,
)

/**
 * Cinema mode: local trailers of other films from the profile's libraries, chosen at random. The filesystem is
 * checked per film and remembered for an hour, so the database schema does not change.
 */
fun Route.trailerRoutes(
    random: RandomQueries,
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
    cache: TrailerCache = TrailerCache(),
) {
    get("/api/v1/trailers") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val count = (call.request.queryParameters["count"]?.toIntOrNull() ?: DEFAULT_COUNT).coerceIn(1, MAX_COUNT)
        val exclude = call.request.queryParameters["exclude"]?.toLongOrNull()
        val visible = profiles.visibleLibraries(session).map { it.id }
        val found =
            withContext(Dispatchers.IO) {
                random
                    .moviePaths(visible)
                    .asSequence()
                    .filter { it.first != exclude }
                    .take(MAX_CHECKED)
                    .mapNotNull { (id, path) -> cache.trailer(id, path)?.let { id } }
                    .take(count)
                    .mapNotNull { id ->
                        catalog.queries
                            .detail(id)
                            ?.summary
                            ?.toResponse()
                            ?.let { TrailerResponse(it, "/api/v1/trailers/$id/stream") }
                    }.toList()
            }
        call.respond(found)
    }
    get("/api/v1/trailers/{id}/stream") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val id = call.parameters["id"]?.toLongOrNull()
        val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
        val detail = id?.let { catalog.queries.detail(it) }?.takeIf { it.summary.libraryId in visible }
        val moviePath = detail?.files?.firstOrNull()?.let { catalog.queries.filePath(it.id)?.second }
        val file = if (id != null && moviePath != null) withContext(Dispatchers.IO) { cache.trailer(id, moviePath) } else null
        if (file == null) {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The film has no local trailer", "trailer")
        } else {
            call.respond(LocalFileContent(file.toFile(), videoType(file.fileName.toString())))
        }
    }
}

/** Trailer of a film by its file, remembered for an hour (also "has none"). */
class TrailerCache(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val known = ConcurrentHashMap<Long, Pair<Long, Path?>>()

    fun trailer(
        itemId: Long,
        moviePath: String,
    ): Path? {
        val now = clock()
        known[itemId]?.takeIf { now - it.first < TTL_MS }?.let { return it.second }
        return LocalTrailers.find(Path.of(moviePath)).also { known[itemId] = now to it }
    }

    private companion object {
        const val TTL_MS = 60 * 60 * 1000L
    }
}

private const val DEFAULT_COUNT = 2
private const val MAX_COUNT = 3

/** At most this many films are checked per request (a large library without trailers would otherwise be read whole). */
private const val MAX_CHECKED = 400
