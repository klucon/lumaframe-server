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

/** A photo timeline month: `2023-04` or `undated`, the count and a preview of the newest photo. */
@Serializable
data class TimelineMonthResponse(
    val month: String,
    val count: Int,
    val image: String?,
)

@Serializable
data class TimelineResponse(
    val months: List<TimelineMonthResponse>,
)

@Serializable
data class TimelinePageResponse(
    val month: String,
    val items: List<ItemSummaryResponse>,
    val total: Int,
    /** The offset for the next page; null = end. */
    val nextOffset: Int?,
)

/** The photo timeline: months by capture date and photos in a month from the newest. */
internal fun Route.timelineRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/libraries/{id}/timeline") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it in visible }
        val timeline = catalog.folders?.timeline
        if (id == null ||
            timeline == null
        ) {
            return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The library does not exist", "library")
        }
        call.respond(TimelineResponse(timeline.months(id).map { TimelineMonthResponse(it.month, it.count, it.cover?.toResponse()?.image) }))
    }
    get("/api/v1/libraries/{id}/timeline/{month}") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it in visible }
        val month = call.parameters["month"].orEmpty()
        val q = call.request.queryParameters
        val limit = q["limit"]?.toIntOrNull()?.coerceIn(1, MAX_TIMELINE_PAGE) ?: DEFAULT_TIMELINE_PAGE
        val offset = q["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val page = id?.let { catalog.folders?.timeline?.photos(it, month, offset, limit) }
        if (page == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The month does not exist", "month")
        call.respond(
            TimelinePageResponse(
                month,
                page.items.map { it.toResponse() },
                page.total,
                (offset + page.items.size).takeIf { it < page.total },
            ),
        )
    }
}

private const val DEFAULT_TIMELINE_PAGE = 60
private const val MAX_TIMELINE_PAGE = 200
