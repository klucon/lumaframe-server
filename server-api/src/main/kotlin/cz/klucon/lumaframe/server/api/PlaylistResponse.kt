/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.storage.PlaylistStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable

/** A playlist in the list. */
@Serializable
data class PlaylistResponse(
    val id: Long,
    val name: String,
    val count: Int,
    val updatedAt: String,
)

/** A playlist with items. */
@Serializable
data class PlaylistDetailResponse(
    val id: Long,
    val name: String,
    val items: List<ItemSummaryResponse>,
)

/** A new / renamed playlist. */
@Serializable
data class PlaylistRequest(
    val name: String,
)

/** Items to add to the end of the playlist. */
@Serializable
data class PlaylistItemsRequest(
    val itemIds: List<Long>,
)

/** Playlists of the signed-in user and profile: TV and web. */
internal fun Route.playlistRoutes(
    catalog: CatalogContext,
    store: PlaylistStore,
    profiles: ProfileService,
    auth: AuthService,
) {
    val api = PlaylistApi(catalog, store, profiles, auth)
    get("/api/v1/playlists") { api.list(call) }
    post("/api/v1/playlists") { api.create(call) }
    get("/api/v1/playlists/{id}") { api.detail(call) }
    put("/api/v1/playlists/{id}") { api.rename(call) }
    delete("/api/v1/playlists/{id}") { api.delete(call) }
    post("/api/v1/playlists/{id}/items") { api.add(call) }
    delete("/api/v1/playlists/{id}/items/{index}") { api.remove(call) }
}

/** Handling of playlist requests. */
private class PlaylistApi(
    val catalog: CatalogContext,
    val store: PlaylistStore,
    val profiles: ProfileService,
    val auth: AuthService,
) {
    suspend fun list(call: ApplicationCall) {
        val session = auth.sessionOf(call) ?: return call.unauthorized()
        call.respond(
            store.list(session.user.id, session.profileId).map { PlaylistResponse(it.id, it.name, it.count, it.updatedAt.toString()) },
        )
    }

    suspend fun create(call: ApplicationCall) {
        val session = auth.requireSessionWithCsrf(call) ?: return
        val name = call.playlistName()
        val id = name?.let { store.create(session.user.id, session.profileId, it) }
        if (name == null || id == null) {
            call.invalidPlaylist()
        } else {
            call.respond(
                HttpStatusCode.Created,
                PlaylistResponse(
                    id,
                    name,
                    0,
                    java.time.Instant
                        .now()
                        .toString(),
                ),
            )
        }
    }

    suspend fun detail(call: ApplicationCall) {
        val session = auth.sessionOf(call) ?: return call.unauthorized()
        val playlist = call.playlistId()?.let { store.get(session.user.id, session.profileId, it) } ?: return call.playlistNotFound()
        val libraries = profiles.visibleLibraries(session).map { it.id }
        call.respond(PlaylistDetailResponse(playlist.id, playlist.name, store.items(playlist.id, libraries).map { it.toResponse() }))
    }

    suspend fun rename(call: ApplicationCall) {
        val session = auth.requireSessionWithCsrf(call) ?: return
        val name = call.playlistName()
        val id = call.playlistId()
        when {
            name == null -> call.invalidPlaylist()
            id == null || !store.rename(session.user.id, session.profileId, id, name) -> call.playlistNotFound()
            else -> call.respond(HttpStatusCode.NoContent)
        }
    }

    suspend fun delete(call: ApplicationCall) {
        val session = auth.requireSessionWithCsrf(call) ?: return
        val id = call.playlistId()
        if (id == null || !store.delete(session.user.id, session.profileId, id)) return call.playlistNotFound()
        call.respond(HttpStatusCode.NoContent)
    }

    suspend fun add(call: ApplicationCall) {
        val session = auth.requireSessionWithCsrf(call) ?: return
        val playlist = call.playlistId()?.let { store.get(session.user.id, session.profileId, it) }
        val requested =
            runCatching { call.receive<PlaylistItemsRequest>() }
                .getOrNull()
                ?.itemIds
                .orEmpty()
                .take(MAX_ADD)
        val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
        val items =
            requested.filter {
                catalog.queries
                    .detail(it)
                    ?.summary
                    ?.libraryId in visible
            }
        val count = if (playlist != null && items.isNotEmpty()) store.add(playlist.id, items) else null
        when {
            playlist == null -> call.playlistNotFound()
            count == null -> call.invalidPlaylist()
            else ->
                call.respond(
                    PlaylistResponse(
                        playlist.id,
                        playlist.name,
                        count,
                        java.time.Instant
                            .now()
                            .toString(),
                    ),
                )
        }
    }

    suspend fun remove(call: ApplicationCall) {
        val session = auth.requireSessionWithCsrf(call) ?: return
        val playlist = call.playlistId()?.let { store.get(session.user.id, session.profileId, it) }
        val index = call.parameters["index"]?.toIntOrNull()
        if (playlist == null || index == null || !store.remove(playlist.id, index)) return call.playlistNotFound()
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun ApplicationCall.playlistId(): Long? = parameters["id"]?.toLongOrNull()

private suspend fun ApplicationCall.playlistName(): String? =
    runCatching { receive<PlaylistRequest>() }
        .getOrNull()
        ?.name
        ?.trim()
        ?.take(MAX_PLAYLIST_NAME)
        ?.takeIf { it.isNotEmpty() }

private suspend fun ApplicationCall.invalidPlaylist() =
    respondProblem(HttpStatusCode.BadRequest, "invalid-playlist", "The playlist cannot be saved", "playlist")

private suspend fun ApplicationCall.playlistNotFound() =
    respondProblem(HttpStatusCode.NotFound, "not-found", "The playlist does not exist", "playlist")

private const val MAX_PLAYLIST_NAME = 120
private const val MAX_ADD = 500

/** My list (favourites) and playlists of the user and profile. */
internal fun Route.userListRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    catalog.favorites?.let { favoriteRoutes(catalog, it, profiles, auth) }
    catalog.playlists?.let { playlistRoutes(catalog, it, profiles, auth) }
    catalog.bookmarks?.let { bookmarkRoutes(catalog, it, profiles, auth) }
    catalog.phoneBackup?.let { phoneBackupRoutes(it, profiles, auth) }
}
