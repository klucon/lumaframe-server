/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.extensions.BuiltinLogos
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.external.AddonProviderFailure
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.util.UUID

private const val MAX_QUERY = 120
private val ACTIONS = setOf("browse", "search", "detail", "episodes", "playback")

internal fun Route.externalVideoRoutes(
    registry: ExtensionRegistry,
    auth: AuthService,
    profiles: ProfileService,
) {
    externalVideoProviders(registry, auth, profiles)
    // `/api/v1/vod/…` is the main path (VOD is not only for administrators); `/admin/external-video` stays for older clients.
    post("/api/v1/admin/external-video/{id}/{action}") { vodAction(call, registry, auth, profiles) }
    post("/api/v1/vod/{id}/{action}") { vodAction(call, registry, auth, profiles) }
    vodFileStreamRoute(FILE_STREAMS)
    vodCategoryRoutes(registry, auth)
}

private suspend fun vodAction(
    call: ApplicationCall,
    registry: ExtensionRegistry,
    auth: AuthService,
    profiles: ProfileService,
) {
    run {
        val session = auth.requireSessionWithCsrf(call) ?: return@run
        if (!profiles.canAccessVod(session)) {
            call.respondProblem(
                HttpStatusCode.Forbidden,
                "forbidden",
                "This account or profile does not have access to VOD.",
                "vod-access-denied",
            )
            return@run
        }
        val id = call.parameters["id"].orEmpty()
        val action = call.parameters["action"].orEmpty()
        val addon = registry.external(id)?.takeIf { action in ACTIONS && action in it.actions() }
        if (addon == null) {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The isolated add-on or its action does not exist")
            return@run
        }
        val body = call.receiveOrNull<JsonObject>() ?: return@run
        val checked = requestBody(action, body, addon.vastAds, addon.episodeOrder)
        if (checked == null) {
            call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Invalid video-on-demand request")
            return@run
        }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val result =
            try {
                withContext(Dispatchers.IO) {
                    val first = invokeVod(registry, id, action, checked)
                    if (action == "episodes" && body.vodText("order") == NEWEST && checked["position"] == JsonPrimitive(1)) {
                        newestEpisodes(first) { position ->
                            invokeVod(
                                registry,
                                id,
                                action,
                                JsonObject(
                                    checked + ("position" to JsonPrimitive(position)),
                                ),
                            )
                        }
                    } else {
                        first
                    }
                }
            } catch (failure: AddonProviderFailure) {
                call.respondProblem(HttpStatusCode.BadGateway, "addon-response", providerMessage(failure.code), failure.code)
                return@run
            }
        val response =
            withContext(Dispatchers.IO) {
                vodResult(registry, addon, action, result, checked["vastAds"] == JsonPrimitive(true))
            }
        if (response == null) {
            call.respondProblem(HttpStatusCode.BadGateway, "addon-response", "The isolated add-on did not finish the request")
        } else {
            call.respond(response)
        }
    }
}

/** The add-on response after a check by action; null = invalid. */
internal fun vodResponse(
    action: String,
    result: JsonElement?,
    domains: List<String>,
    vastAds: Boolean,
): JsonElement? =
    when (action) {
        "playback" -> playback(result as? JsonObject, domains, vastAds)
        "detail" -> (result as? JsonObject)?.let { sanitizeVodTitle(it, domains) }
        "episodes" -> sanitizeVodEpisodes(result, domains)
        else -> sanitizeVodTitles(result as? JsonArray, domains)
    }

/** Tickets of files played through the server. */
internal val FILE_STREAMS = VodFileStreams()

/** Video-on-demand catalogs in memory. */
internal val BROWSE_CACHE = VodBrowseCache()

private fun Route.externalVideoProviders(
    registry: ExtensionRegistry,
    auth: AuthService,
    profiles: ProfileService,
) {
    // The provider logo from the add-on package – for all signed-in users (source badges on posters).
    get("/api/v1/extensions/{id}/logo") {
        if (auth.sessionOf(call) ==
            null
        ) {
            return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        }
        val logo =
            call.parameters["id"]?.let { registry.external(it)?.logo }?.takeIf {
                java.nio.file.Files
                    .isRegularFile(it)
            }
        call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
        call.response.header("X-Content-Type-Options", "nosniff")
        if (logo == null) {
            // A built-in add-on: the logo among the server resources.
            val builtin =
                call.parameters["id"]?.takeIf { registry.external(it) == null && registry.get(it) != null }?.let(BuiltinLogos::png)
                    ?: return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The add-on has no logo", "logo")
            return@get call.respondBytes(builtin, ContentType.Image.PNG)
        }
        val type = if (logo.fileName.toString().endsWith(".webp")) ContentType("image", "webp") else ContentType.Image.PNG
        call.respond(
            io.ktor.server.http.content
                .LocalFileContent(logo.toFile(), type),
        )
    }
    get("/api/v1/admin/external-video") { vodProviders(call, registry, auth, profiles) }
    get("/api/v1/vod/providers") { vodProviders(call, registry, auth, profiles) }
}

private fun requestBody(
    action: String,
    body: JsonObject,
    vastAds: Boolean,
    episodeOrder: Boolean,
): JsonObject? =
    when (action) {
        "browse" -> JsonObject(emptyMap())
        "search" ->
            body
                .vodText("query")
                ?.trim()
                ?.takeIf { it.length in 2..MAX_QUERY }
                ?.let { JsonObject(mapOf("query" to JsonPrimitive(it))) }
        else -> titleRequest(action, body, vastAds, episodeOrder)
    }

private fun titleRequest(
    action: String,
    body: JsonObject,
    vastAds: Boolean,
    episodeOrder: Boolean,
): JsonObject? =
    body.vodText("id")?.takeIf(::validVodId)?.let { id ->
        val values = mutableMapOf("id" to JsonPrimitive(id))
        body.vodText("providerId")?.takeIf(::validProviderId)?.let { values["providerId"] = JsonPrimitive(it) }
        if (action == "episodes") {
            body
                .vodText("season")
                ?.toIntOrNull()
                ?.takeIf { it in vodSeasonRange }
                ?.let { values["season"] = JsonPrimitive(it) }
            body
                .vodText("position")
                ?.toIntOrNull()
                ?.takeIf { it in vodEpisodePositions }
                ?.let { values["position"] = JsonPrimitive(it) }
            // From the newest: an add-on that supports it gets `order`; for the others the server sorts (newestEpisodes).
            if (body.vodText("order") == NEWEST) {
                values.putIfAbsent("position", JsonPrimitive(1))
                if (episodeOrder) values["order"] = JsonPrimitive(NEWEST)
            }
        }
        if (action == "playback") {
            values["widevine"] = JsonPrimitive((body["widevine"] as? JsonPrimitive)?.booleanOrNull == true)
            if (vastAds && body["vastAds"] == JsonPrimitive(true)) values["vastAds"] = JsonPrimitive(true)
        }
        JsonObject(values)
    }

private fun playback(
    value: JsonObject?,
    domains: List<String>,
    vastAds: Boolean,
): JsonObject? {
    value ?: return null
    val url = value.vodText("url")?.takeIf(::httpsUrl)
    val protocol = value.vodText("protocol")?.takeIf { it in setOf("dash", "hls") }
    val licenseUrl = value.vodText("licenseUrl")
    val licenseToken = value.vodText("licenseToken")
    val validLicense =
        licenseUrl == null &&
            licenseToken == null ||
            licenseUrl?.let(::httpsUrl) == true &&
            !licenseToken.isNullOrBlank() &&
            licenseToken.none(Char::isISOControl)
    val fields = value.filterKeys { it in setOf("url", "protocol", "licenseUrl", "licenseToken") }
    val ads = value["adBreaks"]
    return when {
        url == null || protocol == null || !validLicense -> null
        ads == null -> JsonObject(fields)
        vastAds -> sanitizeVodAdBreaks(ads, domains)?.let { JsonObject(fields + ("adBreaks" to it)) }
        else -> null
    }
}

internal fun JsonObject.vodText(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

internal fun validVodId(value: String): Boolean = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

private fun httpsUrl(value: String): Boolean =
    runCatching { URI(value) }
        .getOrNull()
        ?.let { it.scheme == "https" && it.host != null && it.userInfo == null } == true
