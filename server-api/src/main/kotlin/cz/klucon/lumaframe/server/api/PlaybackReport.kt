/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.storage.EventText
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** Reporting a playback problem: what was playing and data from the Info menu. */
@Serializable
data class PlaybackReportRequest(
    val title: String,
    val details: List<PlaybackReportDetail> = emptyList(),
)

@Serializable
data class PlaybackReportDetail(
    val label: String,
    val value: String,
)

/** A viewer reports a problem, the administrator sees it among server events (kind `playback`). */
internal fun Route.playbackReportRoute(
    auth: AuthService,
    ctx: AdminContext,
    limiter: ReportLimiter = ReportLimiter(),
) {
    post("/api/v1/playback/reports") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val body = call.receiveOrNull<PlaybackReportRequest>() ?: return@post
        when {
            body.title.isBlank() ->
                call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "The title is missing", "title")
            !limiter.allow(session.user.id) ->
                call.respondProblem(HttpStatusCode.TooManyRequests, "too-many-attempts", "Too many reports, try again later")
            else -> {
                withContext(
                    Dispatchers.IO,
                ) { ctx.events?.record("playback", EventText.plain(reportMessage(session.user.username, body)), error = true) }
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

/** One event line: who, what and details (no line breaks and with shortened values). */
internal fun reportMessage(
    user: String,
    report: PlaybackReportRequest,
): String {
    val details =
        report.details
            .take(MAX_DETAILS)
            .map { "${it.label.oneLine(MAX_LABEL)}: ${it.value.oneLine(MAX_VALUE)}" }
    return (listOf("${report.title.oneLine(MAX_VALUE)} ($user)") + details).joinToString(" · ")
}

private fun String.oneLine(max: Int) = replace(BLANKS, " ").trim().take(max)

/** At most [max] reports of a user per [windowMillis], so one viewer does not flood the event log. */
internal class ReportLimiter(
    private val max: Int = MAX_REPORTS,
    private val windowMillis: Long = WINDOW_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val sent = mutableMapOf<Long, List<Long>>()

    @Synchronized
    fun allow(user: Long): Boolean {
        val now = clock()
        val recent = sent[user].orEmpty().filter { it > now - windowMillis }
        val allowed = recent.size < max
        sent[user] = if (allowed) recent + now else recent
        return allowed
    }
}

private val BLANKS = Regex("[\\s\\p{Cntrl}]+")
private const val MAX_DETAILS = 20
private const val MAX_LABEL = 60
private const val MAX_VALUE = 160
private const val MAX_REPORTS = 10
private const val WINDOW_MILLIS = 10 * 60_000L
