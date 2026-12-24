/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.storage.ItemSummary
import cz.klucon.lumaframe.server.storage.QueueSource
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable

/** The play queue: items in the order in which they are to be played. */
@Serializable
data class QueueResponse(
    val items: List<ItemSummaryResponse>,
)

/**
 * The queue (shuffle, Play all and autoplay next): `item` = a series or season, otherwise `library`
 * (with `path` = a video library folder). `start` = the item to play from (the rest of the order after it; with a shuffled
 * order it goes to the start). Only libraries visible to the session (account, profile).
 */
internal fun Route.queueRoute(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/queue") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val q = call.request.queryParameters
        val shuffle = q["shuffle"] == "true"
        val limit = q["limit"]?.toIntOrNull()?.coerceIn(1, MAX_QUEUE) ?: MAX_QUEUE
        val queue = catalog.queue
        val item = q["item"]?.toLongOrNull()
        val library = q["library"]?.toLongOrNull()
        val items: List<ItemSummary>? =
            when {
                queue == null -> null
                item != null -> queue.libraryOf(item)?.takeIf { it in visible }?.let { queue.queue(QueueSource.Item(item), shuffle, limit) }
                library == null || library !in visible -> null
                q["path"] != null -> catalog.folders?.queue(library, q["path"].orEmpty(), shuffle, limit)
                else -> queue.queue(QueueSource.Library(library), shuffle, limit)
            }
        if (items == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "Nothing to play", "nothing-to-play")
        call.respond(QueueResponse(startAt(items, q["start"]?.toLongOrNull(), shuffle).map { it.toResponse() }))
    }
}

/** From the item [start]: in order the rest after it, with a shuffled order it moves it to the start. */
internal fun startAt(
    items: List<ItemSummary>,
    start: Long?,
    shuffle: Boolean,
): List<ItemSummary> {
    val index = items.indexOfFirst { it.id == start }
    return when {
        index < 0 -> items
        shuffle -> listOf(items[index]) + (items.subList(0, index) + items.subList(index + 1, items.size))
        else -> items.subList(index, items.size)
    }
}

private const val MAX_QUEUE = 500
