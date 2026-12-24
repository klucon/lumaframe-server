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

/** A person in the results: how many titles they have in accessible libraries, a photo (may be missing). */
@Serializable
data class PersonHitResponse(
    val name: String,
    val count: Int,
    val image: String?,
    /** The person page (/api/v1/people/{id}); null = a name only from the NFO (a link to the listing by name). */
    val personId: Long?,
)

@Serializable
data class SearchResponse(
    val items: List<ItemSummaryResponse>,
    val people: List<PersonHitResponse>,
)

/**
 * Search: `q` = text (at least 2 characters; title names and people's names, diacritics-insensitive),
 * or `person` = titles with this person. Only libraries visible to the account / profile.
 */
internal fun Route.searchRoute(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/search") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val search =
            catalog.search
                ?: return@get call.respondProblem(
                    HttpStatusCode.NotFound,
                    "not-found",
                    "Search is not available",
                    "search-unavailable",
                )
        val q =
            call.request.queryParameters["q"]
                ?.trim()
                .orEmpty()
                .take(MAX_QUERY)
        val person =
            call.request.queryParameters["person"]
                ?.trim()
                .orEmpty()
                .take(MAX_QUERY)
        val limit =
            call.request.queryParameters["limit"]
                ?.toIntOrNull()
                ?.coerceIn(1, MAX_RESULTS) ?: DEFAULT_RESULTS
        when {
            visible.isEmpty() -> call.respond(SearchResponse(emptyList(), emptyList()))
            person.isNotEmpty() ->
                call.respond(
                    SearchResponse(search.byPerson(visible, person, limit).map { it.toResponse() }, emptyList()),
                )
            q.length < MIN_QUERY ->
                call.respondProblem(
                    HttpStatusCode.BadRequest,
                    "invalid-request",
                    "Enter at least 2 characters",
                    "search-too-short",
                )
            else -> {
                val result = search.search(visible, q, limit)
                call.respond(
                    SearchResponse(
                        result.items.map { it.toResponse() },
                        result.people.map(::personHit),
                    ),
                )
            }
        }
    }
}

private const val MIN_QUERY = 2
private const val MAX_QUERY = 100
private const val DEFAULT_RESULTS = 60
private const val MAX_RESULTS = 200

/** A person in the results: the central person's photo, otherwise a photo from the local .actors folder. */
internal fun personHit(p: cz.klucon.lumaframe.server.storage.PersonHit) =
    PersonHitResponse(
        p.name,
        p.count,
        if (p.personPhoto) {
            "/api/v1/people/${p.personId}/image"
        } else {
            p.photo?.let { (item, kind, ord) ->
                "/api/v1/items/$item/people/$kind/$ord/image"
            }
        },
        p.personId,
    )
