/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.extensions.Identification
import cz.klucon.lumaframe.server.storage.MatchFilter
import cz.klucon.lumaframe.server.storage.MediaManagerQueries
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class MediaManagerItemResponse(
    val item: ItemSummaryResponse,
    /** Title and year from the folder (NFO or file name). */
    val localTitle: String,
    val localYear: Int?,
    /** nfo | filename */
    val source: String,
    val provider: String?,
    /** The provider ID; null = not found (or not searched yet). */
    val providerId: String?,
    /** Assigned manually in the Media manager. */
    val manual: Boolean,
    /** Title and year at the provider. */
    val matchedTitle: String?,
    val matchedYear: Int?,
)

@Serializable
data class MediaManagerPageResponse(
    val items: List<MediaManagerItemResponse>,
    /** Title counts by filter: all, matched, unmatched, mismatch, nonfo, manual. */
    val counts: Map<String, Int>,
)

@Serializable
data class SearchHitResponse(
    val providerId: String,
    val title: String,
    val originalTitle: String?,
    val year: Int?,
    val overview: String?,
    val image: String?,
)

@Serializable
data class IdentifySearchResponse(
    /** Add-ons that can search for the title: id → name. */
    val providers: Map<String, String>,
    val results: List<SearchHitResponse>,
)

@Serializable
data class IdentifyRequest(
    val provider: String,
    val providerId: String,
)

@Serializable
data class IdentifyResponse(
    /** The provider knows the title by ID and the metadata was loaded. */
    val found: Boolean,
)

/** The Media manager: an overview of title matching and manual identification. */
fun Route.mediaManagerRoutes(
    queries: MediaManagerQueries,
    identification: Identification?,
    auth: AuthService,
) {
    get("/api/v1/admin/media-manager/libraries/{id}") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val library = call.parameters["id"]?.toLongOrNull() ?: return@get call.respond(HttpStatusCode.NotFound)
        val q = call.request.queryParameters
        val limit = (q["limit"]?.toIntOrNull() ?: MANAGER_PAGE).coerceIn(1, MANAGER_MAX_PAGE)
        val rows = queries.items(library, MatchFilter.of(q["filter"]), q["q"], limit, q["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0)
        call.respond(
            MediaManagerPageResponse(
                rows.map {
                    MediaManagerItemResponse(
                        it.summary.toResponse(),
                        it.localTitle,
                        it.localYear,
                        it.source,
                        it.provider,
                        it.providerId,
                        it.manual,
                        it.matchedTitle,
                        it.matchedYear,
                    )
                },
                queries.counts(library).mapKeys { it.key.code },
            ),
        )
    }
    if (identification != null) {
        identifyRoutes(identification, auth)
        episodeRoutes(identification, auth)
    }
}

private fun Route.identifyRoutes(
    identification: Identification,
    auth: AuthService,
) {
    get("/api/v1/admin/items/{id}/identify") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()
        val q = call.request.queryParameters
        val query = q["q"].orEmpty()
        val hits =
            id?.let {
                withContext(Dispatchers.IO) { identification.search(it, q["provider"], query, q["year"]?.toIntOrNull()) }
            }
        if (id == null || hits == null) {
            return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The title cannot be identified", "identify")
        }
        call.respond(
            IdentifySearchResponse(
                identification.providers(id).toMap(),
                hits.map { SearchHitResponse(it.providerId, it.title, it.originalTitle, it.year, it.overview, it.imageUrl) },
            ),
        )
    }
    post("/api/v1/admin/items/{id}/identify") {
        auth.requireAdmin(call) ?: return@post
        val id = call.parameters["id"]?.toLongOrNull() ?: return@post call.respond(HttpStatusCode.NotFound)
        val body = call.receiveOrNull<IdentifyRequest>() ?: return@post
        val found = withContext(Dispatchers.IO) { identification.assign(id, body.provider, body.providerId) }
        call.respond(IdentifyResponse(found))
    }
    // A bulk Media manager action: the client calls it per title from the selection and shows progress.
    post("/api/v1/admin/items/{id}/reload") {
        auth.requireAdmin(call) ?: return@post
        val id = call.parameters["id"]?.toLongOrNull() ?: return@post call.respond(HttpStatusCode.NotFound)
        val found = withContext(Dispatchers.IO) { identification.reload(id) }
        call.respond(IdentifyResponse(found))
    }
    delete("/api/v1/admin/items/{id}/identify") {
        auth.requireAdmin(call) ?: return@delete
        val id = call.parameters["id"]?.toLongOrNull()
        val removed = id?.let { withContext(Dispatchers.IO) { identification.unassign(it) } } == true
        if (removed) {
            call.respond(
                HttpStatusCode.NoContent,
            )
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The title is not assigned manually", "identify")
        }
    }
}

private const val MANAGER_PAGE = 100
private const val MANAGER_MAX_PAGE = 500
