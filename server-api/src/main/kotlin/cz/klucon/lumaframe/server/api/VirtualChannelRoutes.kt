/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.storage.QueueQueries
import cz.klucon.lumaframe.server.storage.VirtualChannel
import cz.klucon.lumaframe.server.storage.VirtualChannelStore
import cz.klucon.lumaframe.server.storage.VirtualEntry
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant

/** An own virtual channel. */
@Serializable
data class VirtualChannelResponse(
    val id: Long,
    val name: String,
    /** Only this library; null = all video libraries of the profile. */
    val libraryId: Long?,
    /** Only this genre (key as in the library genre filter); null = all. */
    val genre: String?,
)

@Serializable
data class VirtualChannelRequest(
    val name: String,
    val libraryId: Long? = null,
    val genre: String? = null,
)

/** A programme of a virtual channel: the title and when it is on (the first one usually started already). */
@Serializable
data class VirtualProgrammeResponse(
    val item: ItemSummaryResponse,
    val start: String,
    val stop: String,
)

/** A slot of the programme. */
internal data class VirtualSlot(
    val itemId: Long,
    val start: Instant,
    val stop: Instant,
)

/**
 * The order of the channel: films in a fixed random order (by the channel), series episode by episode in order, all
 * interleaved – one title of each film or series per round, so a series does not fill the whole evening.
 */
internal fun virtualOrder(
    entries: List<VirtualEntry>,
    seed: Long,
): List<VirtualEntry> {
    val groups =
        entries
            .groupBy { it.seriesId?.let { s -> "s$s" } ?: "i${it.itemId}" }
            .entries
            .sortedBy { mix(it.key.hashCode().toLong() xor seed) }
            .map { g -> ArrayDeque(g.value.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }, { it.itemId }))) }
    return buildList {
        while (groups.any { it.isNotEmpty() }) groups.forEach { g -> g.removeFirstOrNull()?.let(::add) }
    }
}

/** Slots between [from] and [to]: the programme repeats non-stop since [anchor] (the channel was created). */
internal fun virtualSchedule(
    order: List<VirtualEntry>,
    anchor: Instant,
    from: Instant,
    to: Instant,
): List<VirtualSlot> {
    val total = order.sumOf { it.durationMs }
    if (total <= 0 || !to.isAfter(from)) return emptyList()
    val since = maxOf(0L, Duration.between(anchor, from).toMillis())
    var at = anchor.plusMillis(since - since % total)
    val slots = mutableListOf<VirtualSlot>()
    var i = 0
    while (at < to && slots.size < MAX_SLOTS) {
        val e = order[i]
        val stop = at.plusMillis(e.durationMs)
        if (stop > from) slots += VirtualSlot(e.itemId, at, stop)
        at = stop
        i = (i + 1) % order.size
    }
    return slots
}

/** SplitMix64: a stable shuffle that does not depend on the JVM. */
@Suppress("MagicNumber") // the SplitMix64 constants
private fun mix(value: Long): Long {
    var z = value + -0x61c8864680b583ebL
    z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
    z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
    return z xor (z ushr 31)
}

internal fun Route.virtualChannelRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    val store = catalog.virtualChannels ?: return
    val summaries = catalog.queue ?: return
    get("/api/v1/virtual-channels") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        call.respond(withContext(Dispatchers.IO) { store.list(session.user.id, session.profileId).map { it.toResponse() } })
    }
    post("/api/v1/virtual-channels") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        call.createChannel(store, profiles, session)
    }
    delete("/api/v1/virtual-channels/{id}") {
        val session = auth.requireSessionWithCsrf(call) ?: return@delete
        val id = call.parameters["id"]?.toLongOrNull()
        val removed = id != null && withContext(Dispatchers.IO) { store.remove(session.user.id, session.profileId, id) }
        if (!removed) return@delete call.respondProblem(HttpStatusCode.NotFound, "not-found", "The channel does not exist", "channel")
        call.respond(HttpStatusCode.NoContent)
    }
    get("/api/v1/virtual-channels/{id}/guide") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val hours =
            call.request.queryParameters["hours"]
                ?.toLongOrNull()
                ?.coerceIn(1, MAX_HOURS) ?: DEFAULT_HOURS
        val guide =
            call.parameters["id"]?.toLongOrNull()?.let { id ->
                withContext(Dispatchers.IO) { guide(store, summaries, profiles, session, id, Instant.now(), hours) }
            } ?: return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The channel does not exist", "channel")
        call.respond(guide)
    }
}

private suspend fun ApplicationCall.createChannel(
    store: VirtualChannelStore,
    profiles: ProfileService,
    session: AuthenticatedSession,
) {
    val body = runCatching { receive<VirtualChannelRequest>() }.getOrNull()
    val name =
        body
            ?.name
            ?.trim()
            ?.take(CHANNEL_NAME_MAX)
            .orEmpty()
    val genre =
        body
            ?.genre
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(CHANNEL_NAME_MAX)
    val libraryOk = body?.libraryId == null || body.libraryId in videoLibraries(profiles, session)
    if (name.isEmpty() || !libraryOk) {
        return respondProblem(HttpStatusCode.BadRequest, "invalid-channel", "The name or library is not valid", "channel")
    }
    val id =
        withContext(Dispatchers.IO) { store.add(session.user.id, session.profileId, name, body?.libraryId, genre) }
            ?: return respondProblem(HttpStatusCode.BadRequest, "too-many-channels", "The profile has too many channels", "channel")
    respond(HttpStatusCode.Created, VirtualChannelResponse(id, name, body?.libraryId, genre))
}

private fun guide(
    store: VirtualChannelStore,
    summaries: QueueQueries,
    profiles: ProfileService,
    session: AuthenticatedSession,
    id: Long,
    now: Instant,
    hours: Long,
): List<VirtualProgrammeResponse>? {
    val channel = store.get(session.user.id, session.profileId, id) ?: return null
    val visible = videoLibraries(profiles, session)
    val libraries = channel.libraryId?.let { l -> setOf(l).filter { it in visible } } ?: visible
    val order = virtualOrder(store.entries(libraries, channel.genre), channel.id)
    val slots = virtualSchedule(order, channel.createdAt, now, now.plus(Duration.ofHours(hours)))
    val items = summaries.summaries(slots.map { it.itemId }.distinct()).associateBy { it.id }
    return slots.mapNotNull { s ->
        items[s.itemId]?.let { VirtualProgrammeResponse(it.toResponse(), s.start.toString(), s.stop.toString()) }
    }
}

/** Libraries of the profile a channel may broadcast from: films, series, mixed and videos. */
private fun videoLibraries(
    profiles: ProfileService,
    session: AuthenticatedSession,
): Set<Long> =
    profiles
        .visibleLibraries(session)
        .filter { it.type in VIDEO_TYPES }
        .map { it.id }
        .toSet()

private fun VirtualChannel.toResponse() = VirtualChannelResponse(id, name, libraryId, genre)

private val VIDEO_TYPES = setOf(LibraryType.MOVIES, LibraryType.SHOWS, LibraryType.MIXED, LibraryType.VIDEOS)
private const val CHANNEL_NAME_MAX = 80
private const val MAX_SLOTS = 200
private const val MAX_HOURS = 24L
private const val DEFAULT_HOURS = 6L
