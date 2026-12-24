/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.storage.TitleWatch
import cz.klucon.lumaframe.server.storage.WatchStatsStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.ZoneId

@Serializable
data class MonthStatResponse(
    val month: Int,
    val libraryMs: Long,
    val liveMs: Long,
)

@Serializable
data class TitleStatResponse(
    val item: ItemSummaryResponse,
    val ms: Long,
    /** For a series the number of distinct episodes, for a movie 1. */
    val episodes: Int,
)

@Serializable
data class NamedStatResponse(
    val id: Long?,
    val name: String,
    val ms: Long,
)

@Serializable
data class DayStatResponse(
    val date: String,
    val ms: Long,
)

/** Watch statistics and Year in review for the signed-in profile. */
@Serializable
data class WatchStatsResponse(
    val year: Int,
    /** Years with data (newest first). */
    val years: List<Int>,
    /** Since when the server records watching. */
    val since: String?,
    val totalMs: Long,
    val libraryMs: Long,
    val liveMs: Long,
    val titles: Int,
    val days: Int,
    val months: List<MonthStatResponse>,
    val series: List<TitleStatResponse>,
    val movies: List<TitleStatResponse>,
    val stations: List<NamedStatResponse>,
    val genres: List<NamedStatResponse>,
    val bestDay: DayStatResponse?,
    /** Monday … Sunday. */
    val weekdays: List<Long>,
)

private const val MIN_YEAR = 2000

/** `GET /api/v1/stats?year=` – only one's own watching (account + active profile). */
fun Route.statsRoutes(
    store: WatchStatsStore?,
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    get("/api/v1/stats") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        if (store == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "Statistics are not available", "stats")
        val thisYear = LocalDate.now(zone).year
        val year =
            call.request.queryParameters["year"]
                ?.toIntOrNull()
                ?.takeIf { it in MIN_YEAR..thisYear } ?: thisYear
        val stats = store.stats(session.user.id, session.profileId, year, zone)
        val visible = profiles.visibleLibraries(session).map { it.id }.toSet()

        fun titles(list: List<TitleWatch>) =
            list
                .mapNotNull { t ->
                    catalog.queries
                        .detail(t.itemId)
                        ?.summary
                        ?.takeIf { it.libraryId in visible }
                        ?.let { TitleStatResponse(it.toResponse(), t.ms, t.episodes) }
                }.take(TOP_TITLES)
        call.respond(
            WatchStatsResponse(
                year = stats.year,
                years = (stats.years + thisYear).distinct().sortedDescending(),
                since = stats.since?.toString(),
                totalMs = stats.libraryMs + stats.liveMs,
                libraryMs = stats.libraryMs,
                liveMs = stats.liveMs,
                titles = stats.titles,
                days = stats.days,
                months = stats.months.map { MonthStatResponse(it.month, it.libraryMs, it.liveMs) },
                series = titles(stats.series),
                movies = titles(stats.movies),
                stations = stats.stations.map { NamedStatResponse(it.id, it.name, it.ms) },
                genres = stats.genres.map { NamedStatResponse(null, it.name, it.ms) },
                bestDay = stats.bestDay?.let { DayStatResponse(it.first.toString(), it.second) },
                weekdays = stats.weekdays,
            ),
        )
    }
}

private const val TOP_TITLES = 5
