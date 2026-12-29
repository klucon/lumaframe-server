/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.storage.LiveReminder
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant

/** A programme reminder: channel, start, end and the programme title. */
@Serializable
data class LiveReminderResponse(
    val channelId: Long,
    val start: String,
    val stop: String,
    val title: String,
    /** My TV evening: switch to the channel at the start by itself; older clients leave it out (= only remind). */
    val autoSwitch: Boolean = false,
)

/** Programme reminders of the signed-in user and profile: the web and TV notify before the start. */
internal fun Route.liveReminderRoutes(
    live: LiveTvContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/live/reminders") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val visible = visibleStations(live, profiles, session).map { it.id }.toSet()
        call.respond(
            live.reminders
                .list(session.user.id, session.profileId)
                .filter { it.stationId in visible }
                .map { LiveReminderResponse(it.stationId, it.start.toString(), it.stop.toString(), it.title, it.autoSwitch) },
        )
    }
    put("/api/v1/live/reminders") {
        val session = auth.requireSessionWithCsrf(call) ?: return@put
        val body = runCatching { call.receive<LiveReminderResponse>() }.getOrNull()
        val reminder = body?.let(::reminder)
        val visible = reminder != null && visibleStations(live, profiles, session).any { it.id == reminder.stationId }
        if (reminder == null || !visible || !live.reminders.add(session.user.id, session.profileId, reminder)) {
            return@put call.respondProblem(HttpStatusCode.BadRequest, "invalid-reminder", "The reminder cannot be saved", "reminder")
        }
        call.respond(HttpStatusCode.NoContent)
    }
    delete("/api/v1/live/reminders") {
        val session = auth.requireSessionWithCsrf(call) ?: return@delete
        val channel = call.request.queryParameters["channelId"]?.toLongOrNull()
        val start = call.request.queryParameters["start"]?.let { runCatching { Instant.parse(it) }.getOrNull() }
        if (channel == null || start == null) {
            return@delete call.respondProblem(HttpStatusCode.BadRequest, "invalid-reminder", "The channel or start is missing", "reminder")
        }
        live.reminders.remove(session.user.id, session.profileId, channel, start)
        call.respond(HttpStatusCode.NoContent)
    }
}

/** A reminder from the request: a programme that has not ended yet, with a sensible duration and title. */
private fun reminder(body: LiveReminderResponse): LiveReminder? {
    val start = runCatching { Instant.parse(body.start) }.getOrNull()
    val stop = runCatching { Instant.parse(body.stop) }.getOrNull()
    val title = body.title.trim().take(MAX_TITLE)
    if (start == null || stop == null || title.isEmpty()) return null
    return LiveReminder(body.channelId, start, stop, title, body.autoSwitch).takeIf {
        stop.isAfter(start) && stop.isAfter(Instant.now()) && Duration.between(start, stop) <= MAX_LENGTH
    }
}

private const val MAX_TITLE = 300
private val MAX_LENGTH = Duration.ofHours(12)
