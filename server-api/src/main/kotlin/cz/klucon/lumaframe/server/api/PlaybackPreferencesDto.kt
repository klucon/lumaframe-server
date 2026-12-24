/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.domain.PlaybackPreferences
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable

/** Playback preferences of the active profile: audio language, subtitle language and mode. */
@Serializable
data class PlaybackPreferencesDto(
    /** ISO 639-1/2 in lower case (cs, en, cze); null = no preference. */
    val audioLanguage: String? = null,
    val subtitleLanguage: String? = null,
    /** off | auto (only when the audio is not in the subtitle language) | always | forced (forced only) */
    val subtitleMode: String = "auto",
)

internal fun PlaybackPreferences.toDto() = PlaybackPreferencesDto(audioLanguage, subtitleLanguage, subtitleMode)

internal fun Route.preferenceRoutes(
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/me/preferences") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        call.respond(profiles.preferences.get(session).toDto())
    }
    put("/api/v1/me/preferences") {
        val session = auth.requireSessionWithCsrf(call) ?: return@put
        val body = call.receiveOrNull<PlaybackPreferencesDto>() ?: return@put
        val requested = PlaybackPreferences(body.audioLanguage, body.subtitleLanguage, body.subtitleMode)
        val saved =
            try {
                profiles.preferences.set(session, requested)
            } catch (e: IllegalArgumentException) {
                return@put call.respondProblem(
                    HttpStatusCode.UnprocessableEntity,
                    "invalid-preferences",
                    e.message ?: "Invalid preferences",
                )
            }
        call.respond(saved.toDto())
    }
}

/** The audio language from the profile preference when the client sent none. */
internal fun PlaybackRequest.withProfileLanguage(preferences: () -> PlaybackPreferences): PlaybackRequest =
    if (languages.isNotEmpty()) this else preferences().audioLanguage?.let { copy(languages = listOf(it)) } ?: this
