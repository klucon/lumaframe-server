/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.extensions.live.StationView
import cz.klucon.lumaframe.server.storage.ItemSummary
import cz.klucon.lumaframe.server.storage.LiveProgramme
import cz.klucon.lumaframe.server.storage.QueueQueries
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant

@Serializable
data class LiveProgrammeResponse(
    val start: String,
    val stop: String,
    val title: String,
    val description: String?,
    /** Subtitle / episode title, genre, episode number and year from XMLTV. */
    val subtitle: String? = null,
    val category: String? = null,
    val episode: String? = null,
    val year: Int? = null,
)

/** The guide of one channel in the guide view. */
@Serializable
data class LiveGuideResponse(
    val channelId: Long,
    val programmes: List<LiveProgrammeResponse>,
)

/** What is on the channel and what follows (by the XMLTV guide). */
@Serializable
data class LiveNowResponse(
    val channelId: Long,
    val now: LiveProgrammeResponse?,
    val next: LiveProgrammeResponse?,
)

internal fun LiveProgramme.toResponse() =
    LiveProgrammeResponse(start.toString(), stop.toString(), title, description, subtitle, category, episode, year)

/** The guide: now / next for all channels and the guide of one channel. */
internal fun Route.liveGuideRoutes(
    live: LiveTvContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/live/now") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val stations = visibleStations(live, profiles, session)
        val now = Instant.now()
        val byEpg = programmes(live, stations, now, now.plus(NOW_WINDOW))
        call.respond(
            stations.mapNotNull { st ->
                val list = st.programmes(byEpg)
                val current = list.firstOrNull { it.start <= now && it.stop > now }
                val next = list.firstOrNull { it.start >= (current?.stop ?: now) }
                if (current == null && next == null) null else LiveNowResponse(st.id, current?.toResponse(), next?.toResponse())
            },
        )
    }
    get("/api/v1/live/guide") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val hours = (call.request.queryParameters["hours"]?.toLongOrNull() ?: DEFAULT_HOURS).coerceIn(1, MAX_HOURS)
        val stations = visibleStations(live, profiles, session)
        val now = Instant.now()
        val byEpg = programmes(live, stations, now.minus(GRID_PAST), now.plus(Duration.ofHours(hours)))
        call.respond(
            stations.mapNotNull { st ->
                st.programmes(byEpg).takeIf { it.isNotEmpty() }?.let { list ->
                    LiveGuideResponse(st.id, list.map { it.toResponse() })
                }
            },
        )
    }
    get("/api/v1/live/channels/{id}/guide") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val id = call.parameters["id"]?.toLongOrNull()
        val station = visibleStations(live, profiles, session).firstOrNull { it.id == id }
        if (station == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The channel does not exist", "channel")
        val now = Instant.now()
        call.respond(
            station.programmes(programmes(live, listOf(station), now.minus(GUIDE_PAST), now.plus(GUIDE_AHEAD))).map { it.toResponse() },
        )
    }
}

/** Channels visible in the session (only with access to the Live TV library). */
internal fun visibleStations(
    live: LiveTvContext,
    profiles: ProfileService,
    session: AuthenticatedSession,
): List<StationView> =
    if (profiles.visibleLibraries(session).none { it.type == LibraryType.LIVE_TV }) {
        emptyList()
    } else {
        live.stations.visible(live.service.addons().map { it.id })
    }

/** Programmes of all `epg_id` of the channels' sources in the window. */
internal fun programmes(
    live: LiveTvContext,
    stations: List<StationView>,
    from: Instant,
    to: Instant,
): Map<String, List<LiveProgramme>> =
    live.guide.store
        .programmes(stations.flatMap { it.epgIds }.toSet(), from, to)
        .groupBy { it.epgId }

/** The channel guide: from the first source (in playback order) for which a guide exists. */
internal fun StationView.programmes(byEpg: Map<String, List<LiveProgramme>>): List<LiveProgramme> =
    mergeGuides(epgIds.map { byEpg[it].orEmpty() })

private val NOW_WINDOW = Duration.ofHours(8)
private val GRID_PAST = Duration.ofMinutes(60)
private const val DEFAULT_HOURS = 6L
private const val MAX_HOURS = 30L
private val GUIDE_PAST = Duration.ofHours(3)
private val GUIDE_AHEAD = Duration.ofHours(30)

/** #440: a guide programme ↔ the same title in the viewer's libraries. */
internal fun Route.liveLibraryRoutes(
    live: LiveTvContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/live/channels/{id}/library") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val start = call.request.queryParameters["start"]?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val id = call.parameters["id"]?.toLongOrNull()
        val station = visibleStations(live, profiles, session).firstOrNull { it.id == id }
        when {
            start == null -> call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "The programme start is missing", "start")
            station == null -> call.respondProblem(HttpStatusCode.NotFound, "not-found", "The channel does not exist", "channel")
            else -> {
                val item = withContext(Dispatchers.IO) { libraryItem(live, profiles, session, station, start) }
                if (item == null) {
                    call.respondProblem(HttpStatusCode.NotFound, "not-found", "The programme is not in your libraries", "programme")
                } else {
                    call.respond(item.toResponse())
                }
            }
        }
    }
}

/**
 * #440: the same film or episode as the programme starting at [start] in the libraries the viewer can see (exact match,
 * see [LiveLibraryMatcher]); null = not there.
 */
private fun libraryItem(
    live: LiveTvContext,
    profiles: ProfileService,
    session: AuthenticatedSession,
    station: StationView,
    start: Instant,
): ItemSummary? {
    val programme =
        station.programmes(programmes(live, listOf(station), start, start.plusSeconds(1))).firstOrNull { it.start == start }
    val libraries = profiles.visibleLibraries(session).filter { it.type != LibraryType.LIVE_TV }.map { it.id }
    val id = programme?.let { live.library.match(libraries, it) }
    return id?.let { QueueQueries(live.stations.store.dataSource).summaries(listOf(it)).firstOrNull() }
}
