/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.storage.SmartCollection
import cz.klucon.lumaframe.server.storage.SmartCollectionStore
import cz.klucon.lumaframe.server.storage.SmartFilter
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable

/** A smart collection filter; null = no limit. `sort` = title | added | year. */
@Serializable
data class SmartFilterDto(
    val libraryId: Long? = null,
    val kinds: List<String>? = null,
    val genres: List<String>? = null,
    val yearFrom: Int? = null,
    val yearTo: Int? = null,
    val unwatched: Boolean = false,
    val maxMinutes: Int? = null,
    val addedDays: Int? = null,
    val sort: String = "title",
)

@Serializable
data class CollectionResponse(
    val id: Long,
    val name: String,
    val filter: SmartFilterDto,
    val pinned: Boolean,
)

/** A new collection, or an edit (null = unchanged). */
@Serializable
data class CollectionRequest(
    val name: String? = null,
    val filter: SmartFilterDto? = null,
    val pinned: Boolean? = null,
)

/** Smart collections: the profile's stored filters, pinning to the home page and their items. */
internal fun Route.collectionRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    val store = catalog.collections ?: return
    get("/api/v1/collections") {
        val session = auth.sessionOf(call) ?: return@get call.unauthorized()
        call.respond(store.list(session.user.id, session.profileId).map { it.toResponse() })
    }
    post("/api/v1/collections") { createCollection(call, store, auth) }
    put("/api/v1/collections/{id}") { updateCollection(call, store, auth) }
    delete("/api/v1/collections/{id}") {
        val session = auth.requireSessionWithCsrf(call) ?: return@delete
        val id = call.parameters["id"]?.toLongOrNull()
        if (id != null &&
            store.delete(id, session.user.id, session.profileId)
        ) {
            call.respond(HttpStatusCode.NoContent)
        } else {
            call.collectionNotFound()
        }
    }
    get("/api/v1/collections/{id}/items") { collectionItems(call, store, profiles, auth) }
}

private suspend fun createCollection(
    call: ApplicationCall,
    store: SmartCollectionStore,
    auth: AuthService,
) {
    val session = auth.requireSessionWithCsrf(call) ?: return
    val body = call.receiveOrNull<CollectionRequest>() ?: return
    val name =
        body.name
            ?.trim()
            ?.take(MAX_COLLECTION_NAME)
            ?.takeIf { it.isNotEmpty() }
    val filter = body.filter?.toFilter()
    if (name == null || filter == null) {
        call.invalidCollection()
    } else {
        val id = store.create(session.user.id, session.profileId, name, filter, body.pinned == true)
        call.respond(HttpStatusCode.Created, CollectionResponse(id, name, filter.toDto(), body.pinned == true))
    }
}

private suspend fun updateCollection(
    call: ApplicationCall,
    store: SmartCollectionStore,
    auth: AuthService,
) {
    val session = auth.requireSessionWithCsrf(call) ?: return
    val body = call.receiveOrNull<CollectionRequest>() ?: return
    val name = body.name?.trim()?.take(MAX_COLLECTION_NAME)
    val id = call.parameters["id"]?.toLongOrNull()
    when {
        name != null && name.isEmpty() -> call.invalidCollection()
        id != null && store.update(id, session.user.id, session.profileId, name, body.filter?.toFilter(), body.pinned) ->
            call.respond(HttpStatusCode.NoContent)
        else -> call.collectionNotFound()
    }
}

private suspend fun collectionItems(
    call: ApplicationCall,
    store: SmartCollectionStore,
    profiles: ProfileService,
    auth: AuthService,
) {
    val visible = call.visibleLibraries(auth, profiles) ?: return
    val session = auth.sessionOf(call)
    val collection = call.parameters["id"]?.toLongOrNull()?.let { id -> session?.let { store.get(id, it.user.id, it.profileId) } }
    if (session == null || collection == null) {
        call.collectionNotFound()
    } else {
        val q = call.request.queryParameters
        val limit = q["limit"]?.toIntOrNull()?.coerceIn(1, MAX_COLLECTION_ITEMS) ?: DEFAULT_COLLECTION_ITEMS
        val offset = q["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        call.respond(store.items(collection.filter, visible, session.user.id, session.profileId, limit, offset).map { it.toResponse() })
    }
}

private fun SmartCollection.toResponse() = CollectionResponse(id, name, filter.toDto(), pinned)

private fun SmartFilter.toDto() =
    SmartFilterDto(libraryId, kinds?.toList(), genres?.toList(), yearFrom, yearTo, unwatched, maxMinutes, addedDays, sort)

private fun SmartFilterDto.toFilter() =
    SmartFilter(
        libraryId,
        kinds?.take(MAX_FILTER_VALUES)?.toSet()?.takeIf { it.isNotEmpty() },
        genres
            ?.take(MAX_FILTER_VALUES)
            ?.map { it.take(MAX_COLLECTION_NAME) }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() },
        yearFrom?.coerceIn(MIN_FILTER_YEAR, MAX_FILTER_YEAR),
        yearTo?.coerceIn(MIN_FILTER_YEAR, MAX_FILTER_YEAR),
        unwatched,
        maxMinutes?.coerceIn(1, MAX_FILTER_MINUTES),
        addedDays?.coerceIn(1, MAX_FILTER_DAYS),
        sort.takeIf { it in COLLECTION_SORTS } ?: "title",
    )

private suspend fun ApplicationCall.invalidCollection() =
    respondProblem(
        HttpStatusCode.BadRequest,
        "invalid-collection",
        "The collection cannot be saved (the name or filter is missing)",
        "collection",
    )

private suspend fun ApplicationCall.collectionNotFound() =
    respondProblem(HttpStatusCode.NotFound, "not-found", "The collection does not exist", "collection")

private val COLLECTION_SORTS = setOf("title", "added", "year")
private const val MAX_COLLECTION_NAME = 100
private const val MAX_FILTER_VALUES = 20
private const val MIN_FILTER_YEAR = 1800
private const val MAX_FILTER_YEAR = 2100
private const val MAX_FILTER_MINUTES = 1000
private const val MAX_FILTER_DAYS = 3650
private const val DEFAULT_COLLECTION_ITEMS = 40
private const val MAX_COLLECTION_ITEMS = 200
