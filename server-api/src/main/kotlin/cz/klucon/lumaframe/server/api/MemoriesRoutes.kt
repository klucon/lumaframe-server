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
import java.time.LocalDate
import java.time.temporal.ChronoUnit

@Serializable
data class OnThisDayResponse(
    val yearsAgo: Int,
    val date: String,
    val total: Int,
    val items: List<ItemSummaryResponse>,
)

@Serializable
data class PhotoEventResponse(
    val from: String,
    val to: String,
    val count: Int,
    val image: String?,
)

@Serializable
data class MemoriesResponse(
    /** Photos taken on today's date in earlier years, the most recent year first. */
    val today: List<OnThisDayResponse>,
    /** Automatic albums of events, the newest first. */
    val events: List<PhotoEventResponse>,
)

private const val MAX_RANGE_DAYS = 366L
private const val DEFAULT_PAGE = 60
private const val MAX_PAGE = 200

/** Memories in photos: on this day and automatic albums of events in a photo library. */
fun Route.memoriesRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
    today: () -> LocalDate = LocalDate::now,
) {
    get("/api/v1/libraries/{id}/memories") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it in visible }
        val memories = catalog.folders?.memories
        if (id == null || memories == null) {
            return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The library does not exist", "library")
        }
        call.respond(
            MemoriesResponse(
                memories.onThisDay(id, today()).map { d ->
                    OnThisDayResponse(d.yearsAgo, d.date.toString(), d.total, d.items.map { it.toResponse() })
                },
                memories
                    .events(
                        id,
                    ).map { PhotoEventResponse(it.from.toString(), it.to.toString(), it.count, it.cover?.toResponse()?.image) },
            ),
        )
    }
    get("/api/v1/libraries/{id}/memories/photos") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it in visible }
        val q = call.request.queryParameters
        val range = range(q["from"], q["to"])
        val memories = catalog.folders?.memories
        if (id == null || memories == null || range == null) {
            return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The photos do not exist", "range")
        }
        val limit = q["limit"]?.toIntOrNull()?.coerceIn(1, MAX_PAGE) ?: DEFAULT_PAGE
        val offset = q["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val (from, to) = range
        val page = memories.photos(id, from, to, offset, limit)
        call.respond(
            TimelinePageResponse(
                "$from/$to",
                page.items.map { it.toResponse() },
                page.total,
                (offset + page.items.size).takeIf {
                    it <
                        page.total
                },
            ),
        )
    }
}

/** A range of days from the query; null = invalid or longer than [MAX_RANGE_DAYS]. */
private fun range(
    from: String?,
    to: String?,
): Pair<LocalDate, LocalDate>? {
    val start = from?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val end = to?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val valid = start != null && end != null && ChronoUnit.DAYS.between(start, end) in 0..MAX_RANGE_DAYS
    return if (valid) start to end else null
}
