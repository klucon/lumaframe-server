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
import io.ktor.server.routing.put
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** A command for the player on another device. */
@Serializable
data class RemoteCommandRequest(
    /** play | pause | resume | seek | stop | next | key | text */
    val type: String,
    /** Only for play: a title or episode. */
    val itemId: Long? = null,
    /** For play the start (null = the profile's stored position on the target device), for seek the target position. */
    val positionMs: Long? = null,
    /** Only for key: up | down | left | right | ok | back | home | playpause. */
    val key: String? = null,
    /** Only for text: typed on the phone; the TV searches for it. */
    val text: String? = null,
)

/** A command delivered to the receiver (the TV app). */
@Serializable
data class RemoteCommandResponse(
    val id: Long,
    val type: String,
    val itemId: Long?,
    val positionMs: Long?,
    /** Who sent the command (profile or account), for a short message on the TV. */
    val from: String?,
    /** A remote key; null for other commands. */
    val key: String? = null,
    /** Typed text; null for other commands. */
    val text: String? = null,
)

/** The player state the receiver reports back to the controller. */
@Serializable
data class RemoteStateRequest(
    /** null = nothing is playing. */
    val itemId: Long? = null,
    val positionMs: Long = 0,
    val durationMs: Long? = null,
    val paused: Boolean = false,
)

/** A device that can play, with what it is playing right now. */
@Serializable
data class RemoteTargetResponse(
    val id: String,
    val name: String,
    val profile: String?,
    val item: ItemSummaryResponse?,
    val positionMs: Long,
    val durationMs: Long?,
    val paused: Boolean,
)

/**
 * "Play on…" receivers in the server memory: the TV app waits for commands (long-poll), the controller (web)
 * sees only devices of the same account and sends them commands. Nothing is stored in the database; after a server restart
 * receivers sign in again by themselves with the next wait.
 */
class RemoteHub(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    internal class Receiver(
        val id: String,
        @Volatile var session: AuthenticatedSession,
        @Volatile var name: String,
    ) {
        val commands = Channel<Pair<Long, RemoteCommandResponse>>(QUEUE, BufferOverflow.DROP_OLDEST)
        val waiting = AtomicInteger()

        @Volatile var seenAt = 0L

        @Volatile var state: RemoteStateRequest? = null
    }

    private val receivers = ConcurrentHashMap<String, Receiver>()
    private val ids = AtomicLong()

    /** Registers (refreshes) the session's receiver. */
    internal fun touch(
        id: String,
        session: AuthenticatedSession,
        name: String,
    ): Receiver =
        receivers
            .compute(id) { _, old ->
                (old ?: Receiver(id, session, name)).also {
                    it.session = session
                    it.name = name
                }
            }!!
            .also { it.seenAt = clock() }

    /** Waits for commands up to [waitMs]; returns all pending ones (drops expired ones). */
    internal suspend fun await(
        receiver: Receiver,
        waitMs: Long,
    ): List<RemoteCommandResponse> {
        receiver.waiting.incrementAndGet()
        try {
            // the receiver may sign off (queue closed) while still waiting – that is an empty answer, not an error
            val first = withTimeoutOrNull(waitMs) { receiver.commands.receiveCatching().getOrNull() } ?: return emptyList()
            val all = mutableListOf(first)
            while (true) all += receiver.commands.tryReceive().getOrNull() ?: break
            val now = clock()
            return all.filter { now - it.first <= COMMAND_TTL_MS }.map { it.second }
        } finally {
            receiver.waiting.decrementAndGet()
            receiver.seenAt = clock()
        }
    }

    /** The receiver signed off (the TV app ended). */
    internal fun leave(id: String) {
        receivers.remove(id)?.commands?.close()
    }

    internal fun report(
        receiver: Receiver,
        state: RemoteStateRequest,
    ) {
        receiver.state = state.takeIf { it.itemId != null }
    }

    /** Available receivers of the account (except [exceptId]); those silent for over a minute disappear. */
    internal fun targets(
        userId: Long,
        exceptId: String?,
    ): List<Receiver> {
        val now = clock()
        receivers.values.removeIf { it.waiting.get() == 0 && now - it.seenAt > ALIVE_MS }
        return receivers.values
            .filter { it.session.user.id == userId && it.id != exceptId }
            .sortedBy { it.name.lowercase() }
    }

    internal fun target(
        userId: Long,
        id: String,
    ): Receiver? = targets(userId, null).firstOrNull { it.id == id }

    internal fun send(
        receiver: Receiver,
        request: RemoteCommandRequest,
        from: String?,
    ): RemoteCommandResponse {
        val command =
            RemoteCommandResponse(ids.incrementAndGet(), request.type, request.itemId, request.positionMs, from, request.key, request.text)
        receiver.commands.trySend(clock() to command)
        return command
    }

    companion object {
        const val COMMAND_TTL_MS = 30_000L
        const val ALIVE_MS = 60_000L
        private const val QUEUE = 16
    }
}

private val COMMAND_TYPES = setOf("play", "pause", "resume", "seek", "stop", "next", "key", "text")
private val REMOTE_KEYS = setOf("up", "down", "left", "right", "ok", "back", "home", "playpause", "menu", "volup", "voldown", "mute")
private const val REMOTE_TEXT_MAX = 200
private const val DEFAULT_WAIT_S = 25L
private const val MAX_WAIT_S = 50L
private const val ID_LENGTH = 16

/** The receiver identifier derived from the session token (the same for the whole sign-in, it does not reveal the token). */
private fun ApplicationCall.receiverId(): String? = sessionToken()?.let { AuthService.tokenHash(it).take(ID_LENGTH) }

/** The receiver name: its own (the web composes it from the browser and system), otherwise the session device, profile, account. */
private fun AuthenticatedSession.receiverName(own: String? = null): String =
    own
        ?.filterNot(Char::isISOControl)
        ?.trim()
        ?.take(MAX_RECEIVER_NAME)
        ?.takeIf { it.isNotEmpty() }
        ?: device?.takeIf { it.length <= MAX_RECEIVER_NAME }
        ?: profileName
        ?: user.displayName

private const val MAX_RECEIVER_NAME = 60

/** Play on another device: the receiver (TV) and the controller (web). */
fun Route.remoteRoutes(
    hub: RemoteHub,
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    receiverRoutes(hub, catalog, profiles, auth)
    get("/api/v1/remote/targets") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val visible = profiles.visibleIds(session)
        call.respond(
            hub
                .targets(session.user.id, call.receiverId())
                .filter { session.mayControl(it) }
                .map { it.toResponse(catalog, visible) },
        )
    }
    post("/api/v1/remote/targets/{id}/commands") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val body = call.receiveOrNull<RemoteCommandRequest>() ?: return@post
        val target =
            hub.target(session.user.id, call.parameters["id"].orEmpty())?.takeIf { session.mayControl(it) }
                ?: return@post call.respondProblem(HttpStatusCode.NotFound, "not-found", "The device is no longer available", "target")
        val visible = profiles.visibleIds(session)
        val invalid = body.problem()
        if (invalid != null) return@post call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", invalid, "command")
        // Both the sender and the profile on the target device must see the title.
        if (body.type == "play" && !(target.canPlay(body.itemId, catalog, profiles) && libraryOf(body.itemId, catalog) in visible)) {
            return@post call.respondProblem(
                HttpStatusCode.Forbidden,
                "not-visible",
                "The title is not available in the profile on the device ${target.name}",
                "item",
            )
        }
        hub.send(target, body, session.profileName ?: session.user.displayName)
        call.respond(HttpStatusCode.Accepted, target.toResponse(catalog, visible))
    }
}

/** A command error, or null. */
private fun RemoteCommandRequest.problem(): String? =
    when {
        type !in COMMAND_TYPES -> "Unknown command"
        type == "play" && itemId == null -> "The title is missing"
        type == "seek" && positionMs == null -> "The position is missing"
        type == "key" && key !in REMOTE_KEYS -> "Unknown key"
        type == "text" && (text.isNullOrBlank() || text.length > REMOTE_TEXT_MAX) -> "The text is missing or too long"
        (positionMs ?: 0) < 0 -> "Negative position"
        else -> null
    }

/** The title must be visible in the profile on the target device (kids profile). */
private fun RemoteHub.Receiver.canPlay(
    itemId: Long?,
    catalog: CatalogContext,
    profiles: ProfileService,
): Boolean = libraryOf(itemId, catalog)?.let { it in profiles.visibleIds(session) } ?: false

private fun ProfileService.visibleIds(session: AuthenticatedSession): Set<Long> = visibleLibraries(session).map { it.id }.toSet()

private fun libraryOf(
    itemId: Long?,
    catalog: CatalogContext,
): Long? = itemId?.let { catalog.queries.detail(it) }?.summary?.libraryId

/**
 * A kids profile sees and controls only devices with the same profile – not the main profile's playback
 * nor its devices. Other profiles of the account see all devices of the account (titles only from their own libraries).
 */
internal fun AuthenticatedSession.mayControl(target: RemoteHub.Receiver): Boolean = !child || target.session.profileId == profileId

/** The receiver: waiting for commands, state reports and signing off. */
private fun Route.receiverRoutes(
    hub: RemoteHub,
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/remote/commands") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val id = call.receiverId() ?: return@get
        val wait = (call.request.queryParameters["wait"]?.toLongOrNull() ?: DEFAULT_WAIT_S).coerceIn(0, MAX_WAIT_S)
        val receiver = hub.touch(id, session, session.receiverName(call.request.queryParameters["name"]))
        call.respond(hub.await(receiver, wait * MILLIS))
    }
    delete("/api/v1/remote/commands") {
        auth.requireSessionWithCsrf(call) ?: return@delete
        call.receiverId()?.let(hub::leave)
        call.respond(HttpStatusCode.NoContent)
    }
    put("/api/v1/remote/state") {
        val session = auth.requireSessionWithCsrf(call) ?: return@put
        val body = call.receiveOrNull<RemoteStateRequest>() ?: return@put
        val id = call.receiverId() ?: return@put
        // The receiver may report only a title its profile sees (otherwise foreign metadata could be read through the state).
        val safe =
            if (body.itemId == null ||
                libraryOf(body.itemId, catalog) in profiles.visibleIds(session)
            ) {
                body
            } else {
                RemoteStateRequest()
            }
        hub.report(hub.touch(id, session, session.receiverName(call.request.queryParameters["name"])), safe)
        call.respond(HttpStatusCode.NoContent)
    }
}

private const val MILLIS = 1000L

/** What a device is playing shows only a title from libraries the asking profile sees too ([visible]). */
private fun RemoteHub.Receiver.toResponse(
    catalog: CatalogContext,
    visible: Set<Long>,
): RemoteTargetResponse {
    val s = state
    return RemoteTargetResponse(
        id,
        name,
        session.profileName,
        s
            ?.itemId
            ?.let { catalog.queries.detail(it) }
            ?.summary
            ?.takeIf { it.libraryId in visible }
            ?.toResponse(),
        s?.positionMs ?: 0,
        s?.durationMs,
        s?.paused ?: false,
    )
}
