/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.storage.FavoriteStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable

/** My list: favourite items (only from visible libraries) and IDs of favourite live TV channels. */
@Serializable
data class FavoritesResponse(
    val items: List<ItemSummaryResponse>,
    val stations: List<Long>,
)

/** Favourites / My list of the signed-in user and profile. */
internal fun Route.favoriteRoutes(
    catalog: CatalogContext,
    store: FavoriteStore,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/favorites") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val libraries = profiles.visibleLibraries(session)
        val library = call.request.queryParameters["library"]?.toLongOrNull()
        val ids = libraries.map { it.id }.filter { library == null || it == library }
        val items = if (ids.isEmpty()) emptyList() else store.items(session.user.id, session.profileId, ids)
        val stations =
            if (libraries.any { it.type == LibraryType.LIVE_TV || it.type == LibraryType.RADIO }) {
                store.stationIds(
                    session.user.id,
                    session.profileId,
                )
            } else {
                emptySet()
            }
        call.respond(FavoritesResponse(items.map { it.toResponse() }, stations.sorted()))
    }
    put("/api/v1/favorites/items/{id}") { call.favoriteItem(catalog, store, profiles, auth, true) }
    delete("/api/v1/favorites/items/{id}") { call.favoriteItem(catalog, store, profiles, auth, false) }
    put("/api/v1/favorites/stations/{id}") { call.favoriteStation(store, profiles, auth, true) }
    delete("/api/v1/favorites/stations/{id}") { call.favoriteStation(store, profiles, auth, false) }
}

private suspend fun ApplicationCall.favoriteItem(
    catalog: CatalogContext,
    store: FavoriteStore,
    profiles: ProfileService,
    auth: AuthService,
    favorite: Boolean,
) {
    val session = auth.requireSessionWithCsrf(this) ?: return
    val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
    val id =
        parameters["id"]?.toLongOrNull()?.takeIf {
            catalog.queries
                .detail(it)
                ?.summary
                ?.libraryId in visible
        }
    if (id != null && store.setItem(session.user.id, session.profileId, id, favorite)) {
        respond(HttpStatusCode.NoContent)
    } else {
        respondProblem(HttpStatusCode.NotFound, "not-found", "The item does not exist", "item")
    }
}

private suspend fun ApplicationCall.favoriteStation(
    store: FavoriteStore,
    profiles: ProfileService,
    auth: AuthService,
    favorite: Boolean,
) {
    val session = auth.requireSessionWithCsrf(this) ?: return
    // Radio stations are favourites like channels (big test 28. 12.).
    val live = profiles.visibleLibraries(session).any { it.type == LibraryType.LIVE_TV || it.type == LibraryType.RADIO }
    val id = parameters["id"]?.toLongOrNull()?.takeIf { live }
    if (id != null && store.setStation(session.user.id, session.profileId, id, favorite)) {
        respond(HttpStatusCode.NoContent)
    } else {
        respondProblem(HttpStatusCode.NotFound, "not-found", "The channel does not exist", "station")
    }
}
