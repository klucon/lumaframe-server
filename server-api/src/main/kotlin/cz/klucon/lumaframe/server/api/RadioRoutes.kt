/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.extensions.external.AddonProviderFailure
import cz.klucon.lumaframe.server.extensions.live.StationView
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** Starting a station: [direct] = [url] is the original stream relayed by the server; otherwise play through live TV (HLS). */
@Serializable
data class RadioPlayResponse(
    val direct: Boolean,
    val url: String?,
    val source: Int,
    val codec: String?,
    val bitrate: Int?,
)

@Serializable
data class RadioSongResponse(
    val title: String,
    val at: String,
)

/** What a station plays now (only while somebody listens through the server); null = the station does not send it. */
@Serializable
data class RadioNowResponse(
    val title: String?,
    val history: List<RadioSongResponse>,
    val codec: String?,
    val bitrate: Int?,
    val sampleRate: Int?,
)

/**
 * Internet radio (big test 28. 12.): the stations of radio add-ons for the Radio library, separate from live TV (no guide,
 * no recordings). A station plays in its original quality through `POST /api/v1/radio/stations/{id}/play`; a source the add-on
 * hands out as HLS plays through `POST /api/v1/live/channels/{id}/play` like a channel.
 */
internal fun Route.radioRoutes(
    live: LiveTvContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/radio/stations") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val radio = live.radioAddons()
        val stations = if (listener(profiles, session)) live.stations.visible(radio, ungrouped = radio) else emptyList()
        call.respond(
            stations.map { s ->
                s.toResponse().copy(audio = s.sources.map { LiveAudioResponse(it.audio?.codec, it.audio?.bitrate) })
            },
        )
    }
    post("/api/v1/radio/stations/{id}/play") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val station =
            call.station(live, profiles, session)
                ?: return@post call.respondProblem(HttpStatusCode.NotFound, "not-found", "The station does not exist", "station")
        call.playRadio(live, station)
    }
    get("/api/v1/radio/stations/{id}/now") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val station =
            call.station(live, profiles, session)
                ?: return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The station does not exist", "station")
        val now = live.radio.now(station.id)
        call.respond(
            RadioNowResponse(
                now?.title,
                now?.history.orEmpty().map { (title, at) -> RadioSongResponse(title, at.toString()) },
                now?.codec,
                now?.bitrate,
                now?.sampleRate,
            ),
        )
    }
    radioStreamRoute(live)
}

/** The relayed stream; the address is the ticket from `play`, so players need no sign-in headers. */
private fun Route.radioStreamRoute(live: LiveTvContext) {
    get("/api/v1/radio/streams/{token}") {
        val ticket =
            live.radio.ticket(call.parameters["token"].orEmpty())
                ?: return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The stream has ended")
        val upstream = withContext(Dispatchers.IO) { runCatching { live.radio.open(ticket) }.getOrNull() }
        if (upstream == null || !RadioRelay.audio(upstream.contentType)) {
            upstream?.connection?.disconnect()
            return@get call.respondProblem(
                HttpStatusCode.BadGateway,
                "addon-response",
                "The station is not broadcasting",
                "stream-unavailable",
            )
        }
        call.response.headers.append("Cache-Control", "no-store")
        call.respondOutputStream(ContentType.parse(upstream.contentType)) {
            runCatching { live.radio.relay(ticket, upstream, this) }
        }
    }
}

private fun listener(
    profiles: ProfileService,
    session: AuthenticatedSession,
) = profiles.visibleLibraries(session).any { it.type == LibraryType.RADIO }

private fun ApplicationCall.station(
    live: LiveTvContext,
    profiles: ProfileService,
    session: AuthenticatedSession,
): StationView? {
    val radio = live.radioAddons()
    return parameters["id"]?.toLongOrNull()?.takeIf { listener(profiles, session) }?.let { live.stations.visibleStation(it, radio, radio) }
}

/** The source from `?source=` (default the first); a source the provider does not hand out is skipped. */
private suspend fun ApplicationCall.playRadio(
    live: LiveTvContext,
    station: StationView,
) {
    val first = (request.queryParameters["source"]?.toIntOrNull() ?: 0).coerceIn(0, station.sources.size - 1)
    var failure: AddonProviderFailure? = null
    for (index in first until station.sources.size) {
        val channel = station.sources[index]
        val source =
            try {
                withContext(Dispatchers.IO) { live.service.stream(channel) }
            } catch (e: AddonProviderFailure) {
                failure = e
                continue
            }
        val direct = source.protocol != "hls"
        val url = if (direct) "/api/v1/radio/streams/" + live.radio.issue(station.id, source.url, source.userAgent) else null
        return respond(RadioPlayResponse(direct, url, index, channel.audio?.codec, channel.audio?.bitrate))
    }
    val code = failure?.code ?: "stream-unavailable"
    respondProblem(HttpStatusCode.BadGateway, "addon-response", liveMessage(code), code)
}

/** Radio add-ons: their stations ignore the custom categories of live TV (big test 28. 12.). */
internal fun LiveTvContext.radioAddons(): List<String> = service.addons(radio = true).map { it.id }

/** The add-ons whose stations [session] may play: live TV with a visible Live TV library, radio with a visible Radio library. */
internal fun LiveTvContext.playableAddons(
    profiles: ProfileService,
    session: AuthenticatedSession,
): List<String> {
    val types = profiles.visibleLibraries(session).map { it.type }.toSet()
    val tv = if (LibraryType.LIVE_TV in types) service.addons() else emptyList()
    val radio = if (LibraryType.RADIO in types) service.addons(radio = true) else emptyList()
    return (tv + radio).map { it.id }
}
