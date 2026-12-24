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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class LyricsLineResponse(
    /** The line start in ms from the start of the track. */
    val t: Long,
    val text: String,
)

@Serializable
data class LyricsResponse(
    /** lrc | txt | tags (local) or the add-on ID (lrclib). */
    val source: String,
    val synced: Boolean,
    /** Lines with times; empty for plain text. */
    val lines: List<LyricsLineResponse>,
    val text: String,
    val url: String?,
)

/** Song lyrics of a track file; only files in libraries visible to the session, 404 = no lyrics. */
internal fun Route.lyricsRoute(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/files/{id}/lyrics") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val service = catalog.lyrics
        val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
        val result =
            withContext(Dispatchers.IO) {
                call.parameters["id"]
                    ?.toLongOrNull()
                    ?.let { service?.track(it) }
                    ?.takeIf { it.libraryId in visible }
                    ?.let { service?.lyrics(it) }
            }
        if (result == null) {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "Song lyrics are not available", "lyrics")
        } else {
            call.respond(
                LyricsResponse(
                    result.source,
                    result.synced,
                    result.lines.map { LyricsLineResponse(it.timeMs, it.text) },
                    result.text,
                    result.url,
                ),
            )
        }
    }
}
