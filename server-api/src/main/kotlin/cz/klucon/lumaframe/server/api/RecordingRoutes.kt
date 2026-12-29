/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Recordings and series recordings: list, scheduling, cancelling and deletion. */
internal fun Route.recordingRoutes(
    live: LiveTvContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/live/recordings") {
        val session = auth.sessionOf(call) ?: return@get call.unauthorized()
        call.respond(withContext(Dispatchers.IO) { overview(live, profiles, session) })
    }
    programmeRoutes(live, profiles, auth)
    delete("/api/v1/live/recordings/{id}") {
        val session = auth.requireRecorder(call, live) ?: return@delete
        val r = call.recordingId()?.let { live.recorder.store.get(it) }?.takeIf { it.visibleTo(session) }
        if (r == null) return@delete call.notFound("The recording does not exist", "recording")
        withContext(Dispatchers.IO) { if (r.status.open) cancel(live, r) else live.recorder.delete(r, file = true) }
        call.respond(HttpStatusCode.NoContent)
    }
    ruleRoutes(live, auth)
}

/** Recording a programme from the guide and menus: the client knows the channel and the programme start. */
private fun Route.programmeRoutes(
    live: LiveTvContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    val planner = RecordingPlanner(live)
    post("/api/v1/live/recordings") {
        val session = auth.requireRecorder(call, live) ?: return@post
        val body = call.receiveOrNull<RecordRequest>() ?: return@post
        val found =
            withContext(Dispatchers.IO) {
                programme(live, profiles, session, body.channelId, body.start)?.also { (station, p) ->
                    planner.record(session.user.id, station, p, body.repeat)
                }
            }
        if (found != null) call.respond(HttpStatusCode.NoContent) else call.notRecordable()
    }
    delete("/api/v1/live/recordings") {
        val session = auth.requireRecorder(call, live) ?: return@delete
        val q = call.request.queryParameters
        val found =
            withContext(Dispatchers.IO) {
                programme(live, profiles, session, q["channelId"]?.toLongOrNull(), q["start"])?.also { (station, p) ->
                    val store = live.recorder.store
                    // Only an administrator may cancel another user's rule or recording, others only their own.
                    if (q["repeat"] == "1") {
                        store.rule(station.id, p.title)?.takeIf { it.visibleTo(session) }?.let { store.deleteRule(it.id) }
                    } else {
                        store.find(station.id, p.start)?.takeIf { it.visibleTo(session) }?.let { cancel(live, it) }
                    }
                }
            }
        if (found != null) call.respond(HttpStatusCode.NoContent) else call.notRecordable()
    }
}

private fun Route.ruleRoutes(
    live: LiveTvContext,
    auth: AuthService,
) {
    put("/api/v1/live/recordings/rules/{id}") {
        val session = auth.requireRecorder(call, live) ?: return@put
        val body = call.receiveOrNull<RecordingRuleRequest>() ?: return@put
        val rule = live.recorder.store.rule(call.recordingId(), session)
        when {
            rule == null -> call.notFound("The series recording does not exist", "recording")
            body.keep != null && body.keep !in 1..MAX_KEEP ->
                call.respondProblem(
                    HttpStatusCode.BadRequest,
                    "invalid-recording",
                    "The number of recordings must be 1–$MAX_KEEP",
                    "recording-keep",
                )
            listOfNotNull(body.maxAgeDays, body.watchedAgeDays).any { it !in 0..MAX_AGE_DAYS } ->
                call.respondProblem(
                    HttpStatusCode.BadRequest,
                    "invalid-recording",
                    "The number of days must be 0–$MAX_AGE_DAYS",
                    "recording-age",
                )
            else -> {
                live.recorder.store.saveRule(rule.userId, rule.stationId, rule.title, body.keep, body.maxAgeDays, body.watchedAgeDays)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
    delete("/api/v1/live/recordings/rules/{id}") {
        val session = auth.requireRecorder(call, live) ?: return@delete
        val rule =
            live.recorder.store.rule(call.recordingId(), session)
                ?: return@delete call.notFound("The series recording does not exist", "recording")
        live.recorder.store.deleteRule(rule.id)
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun ApplicationCall.recordingId(): Long? = parameters["id"]?.toLongOrNull()

private suspend fun ApplicationCall.notRecordable() =
    respondProblem(HttpStatusCode.BadRequest, "invalid-recording", "The programme cannot be recorded", "not-recordable")

private const val MAX_KEEP = 100
internal const val MAX_AGE_DAYS = 3650
