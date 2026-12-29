/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.ProfileService
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** A new watch-together room for a title. */
@Serializable
data class TogetherNewRequest(
    val itemId: Long,
    val positionMs: Long = 0,
)

/** Playback change for everybody in the room. */
@Serializable
data class TogetherStateRequest(
    /** play | pause | seek | item */
    val action: String,
    val positionMs: Long = 0,
    /** Only for item: another title (for example the next episode). */
    val itemId: Long? = null,
)

/** The room as members see it. */
@Serializable
data class TogetherRoomResponse(
    val code: String,
    val itemId: Long,
    /** The title when the member's profile sees it, else null. */
    val item: ItemSummaryResponse?,
    /** The position at the moment of the answer (playback runs on in the meantime). */
    val positionMs: Long,
    val paused: Boolean,
    /** Grows with every change; the next wait asks for a version greater than this. */
    val version: Long,
    val members: List<String>,
    /** The last change and who made it, for a short message on the screen. */
    val action: String?,
    val by: String?,
)

/**
 * Watch together from different places: rooms only in the server memory, like Play on…. Anybody signed in on
 * the server who knows the code and sees the title in their profile may join; play, pause and seek apply to everybody.
 */
class TogetherHub(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    internal data class Snapshot(
        val version: Long,
        val itemId: Long,
        val positionMs: Long,
        val paused: Boolean,
        /** When [positionMs] was valid. */
        val at: Long,
        val action: String?,
        val by: String?,
    ) {
        fun positionAt(now: Long): Long = if (paused) positionMs else positionMs + (now - at).coerceAtLeast(0)
    }

    internal class Room(
        val code: String,
        initial: Snapshot,
    ) {
        val state = MutableStateFlow(initial)

        /** Member key (sign-in hash) → (name, last seen). */
        val members = ConcurrentHashMap<String, Pair<String, Long>>()

        @Volatile var touchedAt = initial.at
    }

    private val rooms = ConcurrentHashMap<String, Room>()
    private val random = SecureRandom()

    internal fun create(
        itemId: Long,
        positionMs: Long,
        member: String,
        name: String,
    ): Room {
        reap()
        val now = clock()
        val code = generateSequence { code() }.first { !rooms.containsKey(it) }
        val room = Room(code, Snapshot(1, itemId, positionMs.coerceAtLeast(0), true, now, "create", name))
        room.members[member] = name to now
        rooms[code] = room
        return room
    }

    internal fun room(code: String): Room? {
        reap()
        return rooms[code.uppercase()]
    }

    internal fun join(
        room: Room,
        member: String,
        name: String,
    ) {
        val now = clock()
        val isNew = room.members.put(member, name to now) == null
        room.touchedAt = now
        if (isNew) room.state.value = room.state.value.copy(version = room.state.value.version + 1, action = "join", by = name)
    }

    internal fun leave(
        room: Room,
        member: String,
    ) {
        val name = room.members.remove(member)?.first ?: return
        if (room.members.isEmpty()) {
            rooms.remove(room.code)
        } else {
            room.state.value = room.state.value.copy(version = room.state.value.version + 1, action = "leave", by = name)
        }
    }

    /** Applies a member's change; the position is taken as valid now. */
    internal fun change(
        room: Room,
        request: TogetherStateRequest,
        name: String,
    ) {
        val now = clock()
        room.touchedAt = now
        synchronized(room) {
            val s = room.state.value
            room.state.value =
                s.copy(
                    version = s.version + 1,
                    itemId = request.itemId?.takeIf { request.action == "item" } ?: s.itemId,
                    positionMs = request.positionMs.coerceAtLeast(0),
                    paused =
                        when (request.action) {
                            "play" -> false
                            "pause", "item" -> true
                            else -> s.paused
                        },
                    at = now,
                    action = request.action,
                    by = name,
                )
        }
    }

    /** Waits until the room changes past [since] (at most [waitMs]); returns the current state either way. */
    internal suspend fun await(
        room: Room,
        member: String,
        since: Long,
        waitMs: Long,
    ): Snapshot {
        room.members.computeIfPresent(member) { _, v -> v.first to clock() }
        withTimeoutOrNull(waitMs) { room.state.first { it.version > since } }
        room.members.computeIfPresent(member) { _, v -> v.first to clock() }
        return room.state.value
    }

    /** Members who stopped waiting leave; empty rooms and rooms without activity for 6 hours end. */
    internal fun reap() {
        val now = clock()
        rooms.values.forEach { room ->
            room.members.entries
                .filter { now - it.value.second > MEMBER_ALIVE_MS }
                .forEach { leave(room, it.key) }
            if (room.members.isEmpty() || now - room.touchedAt > ROOM_IDLE_MS) rooms.remove(room.code)
        }
    }

    internal fun now(): Long = clock()

    private fun code(): String = (1..CODE_LENGTH).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("")

    companion object {
        /** Without easily confused characters (0/O, 1/I/L). */
        const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        const val CODE_LENGTH = 6
        const val MEMBER_ALIVE_MS = 90_000L
        const val ROOM_IDLE_MS = 6 * 60 * 60 * 1000L
    }
}

fun Route.togetherRoutes(
    hub: TogetherHub,
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    post("/api/v1/together") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val body = call.receiveOrNull<TogetherNewRequest>() ?: return@post
        if (!sees(body.itemId, session, catalog, profiles)) {
            return@post call.respondProblem(HttpStatusCode.NotFound, "not-found", "The title does not exist", "item")
        }
        val room = hub.create(body.itemId, body.positionMs, call.memberKey(), session.memberName())
        call.respond(HttpStatusCode.Created, room.state.value.toResponse(room, catalog, profiles, session, hub))
    }
    post("/api/v1/together/{code}/join") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val room = call.room(hub) ?: return@post
        // A kids profile (or anybody) joins only a title their own profile sees.
        if (!sees(room.state.value.itemId, session, catalog, profiles)) {
            return@post call.respondProblem(HttpStatusCode.Forbidden, "not-visible", "The title is not available in your profile", "item")
        }
        hub.join(room, call.memberKey(), session.memberName())
        call.respond(room.state.value.toResponse(room, catalog, profiles, session, hub))
    }
    togetherMemberRoutes(hub, catalog, profiles, auth)
}

private fun Route.togetherMemberRoutes(
    hub: TogetherHub,
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/together/{code}") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val room = call.memberRoom(hub) ?: return@get
        val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0
        val wait = (call.request.queryParameters["wait"]?.toLongOrNull() ?: DEFAULT_WAIT_S).coerceIn(0, MAX_WAIT_S)
        val snapshot = hub.await(room, call.memberKey(), since, wait * MILLIS_PER_S)
        call.respond(snapshot.toResponse(room, catalog, profiles, session, hub))
    }
    post("/api/v1/together/{code}/state") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val body = call.receiveOrNull<TogetherStateRequest>() ?: return@post
        val room = call.memberRoom(hub) ?: return@post
        when {
            body.action !in ACTIONS -> call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Unknown action", "action")
            body.action == "item" && !sees(body.itemId, session, catalog, profiles) ->
                call.respondProblem(HttpStatusCode.NotFound, "not-found", "The title does not exist", "item")
            else -> {
                hub.change(room, body, session.memberName())
                call.respond(room.state.value.toResponse(room, catalog, profiles, session, hub))
            }
        }
    }
    delete("/api/v1/together/{code}") {
        auth.requireSessionWithCsrf(call) ?: return@delete
        hub.room(call.parameters["code"].orEmpty())?.let { hub.leave(it, call.memberKey()) }
        call.respond(HttpStatusCode.NoContent)
    }
}

private suspend fun ApplicationCall.room(hub: TogetherHub): TogetherHub.Room? =
    hub.room(parameters["code"].orEmpty())
        ?: null.also { respondProblem(HttpStatusCode.NotFound, "not-found", "The room does not exist or has ended", "room") }

/** The room only for its members (the code alone does not reveal what others watch – join first). */
private suspend fun ApplicationCall.memberRoom(hub: TogetherHub): TogetherHub.Room? =
    hub.room(parameters["code"].orEmpty())?.takeIf { it.members.containsKey(memberKey()) }
        ?: null.also { respondProblem(HttpStatusCode.NotFound, "not-found", "The room does not exist or has ended", "room") }

private fun sees(
    itemId: Long?,
    session: AuthenticatedSession,
    catalog: CatalogContext,
    profiles: ProfileService,
): Boolean {
    val library = itemId?.let { catalog.queries.detail(it) }?.summary?.libraryId ?: return false
    return profiles.visibleLibraries(session).any { it.id == library }
}

private fun TogetherHub.Snapshot.toResponse(
    room: TogetherHub.Room,
    catalog: CatalogContext,
    profiles: ProfileService,
    session: AuthenticatedSession,
    hub: TogetherHub,
): TogetherRoomResponse {
    val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
    val now = hub.now()
    return TogetherRoomResponse(
        room.code,
        itemId,
        catalog.queries
            .detail(itemId)
            ?.summary
            ?.takeIf { it.libraryId in visible }
            ?.toResponse(),
        positionAt(now),
        paused,
        version,
        room.members.values
            .map { it.first }
            .sorted(),
        action,
        by,
    )
}

/** A member = one sign-in (a phone and a TV of the same account are two members). */
private fun ApplicationCall.memberKey(): String = sessionToken()?.let { AuthService.tokenHash(it).take(MEMBER_KEY_LENGTH) } ?: ""

private fun AuthenticatedSession.memberName(): String = (profileName ?: user.displayName.ifBlank { user.username }).take(NAME_MAX)

private val ACTIONS = setOf("play", "pause", "seek", "item")
private const val DEFAULT_WAIT_S = 25L
private const val MAX_WAIT_S = 50L
private const val MILLIS_PER_S = 1000L
private const val MEMBER_KEY_LENGTH = 16
private const val NAME_MAX = 60
