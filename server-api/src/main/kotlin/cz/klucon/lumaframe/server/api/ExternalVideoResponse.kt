/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.extensions.ExtensionPoint
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class ExternalVideoResponse(
    val id: String,
    val name: String,
    val icon: String,
    /** The provider logo from the add-on package. */
    val logo: String? = null,
)

/** Enabled video-on-demand add-ons available to the account / profile. */
internal fun vodAddons(registry: ExtensionRegistry): List<ExternalVideoResponse> =
    registry
        .list()
        .filter { it.enabled && registry.external(it.manifest.id) != null && ExtensionPoint.VIDEO_ON_DEMAND in it.manifest.points }
        .map { ExternalVideoResponse(it.manifest.id, it.manifest.name, it.manifest.icon, extensionLogo(registry, it.manifest.id)) }

internal suspend fun vodProviders(
    call: ApplicationCall,
    registry: ExtensionRegistry,
    auth: AuthService,
    profiles: ProfileService,
) {
    val session = auth.sessionOf(call) ?: return call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
    call.response.header(HttpHeaders.CacheControl, "no-store")
    call.respond(if (profiles.canAccessVod(session)) withContext(Dispatchers.IO) { vodAddons(registry) } else emptyList())
}

/** A human-readable message for the provider's machine error code. */
internal fun providerMessage(code: String): String =
    when (code) {
        "result-expired" -> "The result expired. Load the title again."
        "stream-unavailable" -> "The provider offers no compatible stream for this title."
        "not-found" -> "The provider does not have this title or its detail."
        "stream-limit" -> "Oneplay reached the concurrent streaming limit. Stop playback on another device and try again in a few minutes."
        "provider-playback" -> "Oneplay could not start playback (4056). Try playing the title again."
        "provider-profile" -> "Oneplay rejected the action due to a profile or permission issue (4060). Check your Oneplay profile."
        "provider-account" -> "Oneplay reported an account or service issue (4095). Check your Oneplay account."
        "provider-system" -> "Oneplay is experiencing technical problems (500). Try again later."
        "provider-auth" -> "The provider denied access. Check the credentials and profile in the add-on settings."
        "catalog-unsupported" -> "This add-on version supports search by title."
        "addon-transport" -> "The connection to the isolated add-on failed."
        else -> "The provider rejected the request or did not respond."
    }
