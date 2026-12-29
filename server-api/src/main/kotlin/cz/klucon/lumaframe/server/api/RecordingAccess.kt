/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.extensions.live.StationView
import cz.klucon.lumaframe.server.storage.LiveProgramme
import cz.klucon.lumaframe.server.storage.Recording
import cz.klucon.lumaframe.server.storage.RecordingRule
import cz.klucon.lumaframe.server.storage.RecordingStatus
import cz.klucon.lumaframe.server.storage.RecordingStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import java.time.Instant

/** May the session record: administrators and users they allowed; a restricted profile may not. */
internal fun mayRecord(
    live: LiveTvContext,
    session: AuthenticatedSession,
): Boolean {
    val options = live.recorder.settings.read()
    val user = session.user
    return live.recorder.available && options.folder != null && session.isOwner && (user.role == Role.ADMIN || user.id in options.users)
}

/** The programme's recording state for menus; null = recording is not possible. */
internal fun recordState(
    live: LiveTvContext,
    session: AuthenticatedSession,
    station: StationView,
    p: LiveProgramme,
): RecordState? {
    if (!mayRecord(live, session) || live.recorder.sources(station).isEmpty()) return null
    val store = live.recorder.store
    return RecordState(
        recorded = store.find(station.id, p.start)?.status?.open == true,
        repeated = store.rules().any { it.stationId == station.id && it.title == p.title },
    )
}

internal data class RecordState(
    val recorded: Boolean,
    val repeated: Boolean,
)

/** A pending recording is cancelled (the rule does not reschedule it), a running one is stopped and the recorded part saved. */
internal fun cancel(
    live: LiveTvContext,
    r: Recording,
) {
    when (r.status) {
        RecordingStatus.SCHEDULED -> live.recorder.store.setStatus(r.id, RecordingStatus.CANCELLED)
        RecordingStatus.RECORDING -> live.recorder.stop(r.id)
        else -> Unit
    }
}

internal fun overview(
    live: LiveTvContext,
    profiles: ProfileService,
    session: AuthenticatedSession,
): RecordingsResponse {
    if (!mayRecord(live, session)) return RecordingsResponse(false, emptyList(), emptyList(), emptyList())
    val stations = visibleStations(live, profiles, session).filter { live.recorder.sources(it).isNotEmpty() }
    val provider =
        stations.associate {
            it.id to
                live.recorder
                    .sources(it)
                    .first()
                    .addonId
        }
    val store = live.recorder.store
    val open = store.open()
    val blocked = conflicts(open, live.recorder.settings.read(), { provider[it.stationId] }, live.service::connectionLimit)
    return RecordingsResponse(
        true,
        stations.map { it.id },
        store.all().filter { it.visibleTo(session) }.map { it.toResponse(it.id in blocked) },
        store
            .rules()
            .filter {
                it.visibleTo(session)
            }.map { RecordingRuleResponse(it.id, it.stationId, it.title, it.keep, it.userName, it.maxAgeDays, it.watchedAgeDays) },
    )
}

/** A programme from the guide of a visible channel that may be recorded from; [start] null = the programme currently on. */
internal fun programme(
    live: LiveTvContext,
    profiles: ProfileService,
    session: AuthenticatedSession,
    stationId: Long?,
    start: String?,
): Pair<StationView, LiveProgramme>? {
    val now = Instant.now()
    val at = if (start == null) now else runCatching { Instant.parse(start) }.getOrNull()
    val station = visibleStations(live, profiles, session).firstOrNull { it.id == stationId && live.recorder.sources(it).isNotEmpty() }
    if (at == null || station == null) return null
    return station
        .programmes(programmes(live, listOf(station), at, at.plusSeconds(1)))
        .firstOrNull { it.stop > now && if (start == null) it.start <= at else it.start == at }
        ?.let { station to it }
}

internal fun RecordingStore.rule(
    stationId: Long,
    title: String,
) = rules().firstOrNull { it.stationId == stationId && it.title == title }

internal fun RecordingStore.rule(
    id: Long?,
    session: AuthenticatedSession,
) = rules().firstOrNull { it.id == id && it.visibleTo(session) }

/** Administrators see everyone's recordings, others only their own. */
internal fun Recording.visibleTo(session: AuthenticatedSession) = session.user.role == Role.ADMIN || userId == session.user.id

internal fun RecordingRule.visibleTo(session: AuthenticatedSession) = session.user.role == Role.ADMIN || userId == session.user.id

internal suspend fun AuthService.requireRecorder(
    call: ApplicationCall,
    live: LiveTvContext,
): AuthenticatedSession? {
    val session = requireSessionWithCsrf(call) ?: return null
    val allowed = mayRecord(live, session)
    if (!allowed) call.respondProblem(HttpStatusCode.Forbidden, "recording-forbidden", "Recording is not allowed or not set up")
    return session.takeIf { allowed }
}
