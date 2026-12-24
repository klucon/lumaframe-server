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

/** A library subfolder (for example a YouTube channel): file count and a preview from the newest. */
@Serializable
data class FolderResponse(
    val name: String,
    /** The relative path in the library – the value of the `path` parameter for further browsing. */
    val path: String,
    val count: Int,
    val image: String?,
)

@Serializable
data class FolderPageResponse(
    val path: String,
    val folders: List<FolderResponse>,
    val items: List<ItemSummaryResponse>,
    val total: Int,
    /** The offset for the next page of files; null = end. */
    val nextOffset: Int?,
)

/** Browsing the library by folders (video libraries: folder = channel or album). */
internal fun Route.folderRoute(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/libraries/{id}/folders") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it in visible }
        val q = call.request.queryParameters
        val limit = q["limit"]?.toIntOrNull()?.coerceIn(1, MAX_FOLDER_PAGE) ?: DEFAULT_FOLDER_PAGE
        val offset = q["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val page = id?.let { catalog.folders?.browse(it, q["path"].orEmpty(), q["recursive"] == "true", offset, limit) }
        if (page == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The folder does not exist", "folder")
        call.respond(
            FolderPageResponse(
                page.path,
                page.folders.map { f ->
                    FolderResponse(f.name, f.path, f.count, f.newest?.let { n -> n.toResponse().image })
                },
                page.items.map { it.toResponse() },
                page.total,
                (offset + page.items.size).takeIf { it < page.total },
            ),
        )
    }
}

private const val DEFAULT_FOLDER_PAGE = 60
private const val MAX_FOLDER_PAGE = 200
