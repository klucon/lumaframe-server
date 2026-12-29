/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.storage.LiveProgramme
import cz.klucon.lumaframe.server.storage.QueueQueries
import cz.klucon.lumaframe.server.storage.TodayQueries
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant

/** A live programme in "What is worth watching today?" and why it is there. */
@Serializable
data class TodayLiveResponse(
    val channelId: Long,
    val channelName: String,
    val programme: LiveProgrammeResponse,
    /** `channel` = a channel the viewer watches most, `genre` = the guide genre matches a genre they watch. */
    val reason: String,
)

/** "What is worth watching today?": unwatched titles by the viewer's genres and upcoming live programmes. */
@Serializable
data class TodayResponse(
    /** Genres the selection is based on (labels from the library), most watched first. */
    val genres: List<String>,
    val items: List<ItemSummaryResponse>,
    val live: List<TodayLiveResponse>,
)

/** Registered only with a history database and the item queries (otherwise there is nothing to base it on). */
internal fun Route.todayRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    val today = catalog.today ?: return
    val summaries = catalog.queue ?: return
    val live = catalog.live
    get("/api/v1/today") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        call.respond(withContext(Dispatchers.IO) { today(today, summaries, live, profiles, session, Instant.now()) })
    }
}

private fun today(
    today: TodayQueries,
    summaries: QueueQueries,
    live: LiveTvContext?,
    profiles: ProfileService,
    session: AuthenticatedSession,
    now: Instant,
): TodayResponse {
    val libraries = profiles.visibleLibraries(session).filter { it.type != LibraryType.LIVE_TV }.map { it.id }
    val genres = today.genres(session.user.id, session.profileId, TOP_GENRES)
    val picks = today.picks(session.user.id, session.profileId, libraries, genres.map { it.genre }, ITEMS)
    val items = summaries.summaries(picks).map { it.toResponse() }
    val upcoming = live?.let { upcoming(it, today, profiles, session, genres.map { g -> g.label }, now) }.orEmpty()
    return TodayResponse(genres.map { it.label }, items, upcoming)
}

/**
 * Live programmes starting in the next [AHEAD]: on the channels the viewer watches most (only programmes of at least
 * [MIN_LENGTH], so not news flashes), or with a guide genre equal to a genre they watch (exact, case-insensitive).
 */
private fun upcoming(
    live: LiveTvContext,
    today: TodayQueries,
    profiles: ProfileService,
    session: AuthenticatedSession,
    genres: List<String>,
    now: Instant,
): List<TodayLiveResponse> {
    val stations = visibleStations(live, profiles, session)
    if (stations.isEmpty()) return emptyList()
    val favourite = today.stations(session.user.id, session.profileId, TOP_STATIONS).toSet()
    val wanted = genres.map { it.lowercase() }.toSet()
    val byEpg = programmes(live, stations, now, now.plus(AHEAD))
    return stations
        .flatMap { station ->
            station.programmes(byEpg).filter { it.start >= now && it.start < now.plus(AHEAD) }.mapNotNull { p ->
                val reason =
                    when {
                        station.id in favourite && p.length() >= MIN_LENGTH -> "channel"
                        p.category?.lowercase() in wanted -> "genre"
                        else -> null
                    }
                reason?.let { TodayLiveResponse(station.id, station.station.customName ?: station.station.name, p.toResponse(), it) }
            }
        }.sortedBy { it.programme.start }
        .take(LIVE)
}

private fun LiveProgramme.length(): Duration = Duration.between(start, stop)

private const val TOP_GENRES = 5
private const val TOP_STATIONS = 3
private const val ITEMS = 20
private const val LIVE = 12
private val AHEAD = Duration.ofHours(12)
private val MIN_LENGTH = Duration.ofMinutes(40)
