/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.storage.DisplayBoard
import cz.klucon.lumaframe.server.storage.DisplayBoardStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.LocalDate

/**
 * One slide of a board: `text` (title, text), `photos` (random photos of a library), `memories` (on this day in the
 * library), `clock` (time and date) or `video` (a title played without sound). [seconds] = own time, else the board's.
 */
@Serializable
data class DisplaySlide(
    val type: String,
    val title: String? = null,
    val text: String? = null,
    val libraryId: Long? = null,
    val itemId: Long? = null,
    val count: Int? = null,
    val seconds: Int? = null,
)

@Serializable
data class DisplayBoardRequest(
    val name: String,
    val slides: List<DisplaySlide>,
    val seconds: Int = DEFAULT_SECONDS,
)

@Serializable
data class DisplayBoardResponse(
    val id: Long,
    val name: String,
    val slides: List<DisplaySlide>,
    val seconds: Int,
    val updatedAt: String,
)

/** A slide ready to show: photos and the video as catalogue items of libraries the session may see. */
@Serializable
data class DisplayPlaySlide(
    val type: String,
    val title: String?,
    val text: String?,
    val seconds: Int,
    val items: List<ItemSummaryResponse>,
)

@Serializable
data class DisplayPlayResponse(
    val id: Long,
    val name: String,
    val slides: List<DisplayPlaySlide>,
)

private const val DEFAULT_SECONDS = 15
private const val MAX_SLIDES = 50
private const val MAX_BOARD_NAME = 80
private const val MAX_TITLE = 200
private const val MAX_TEXT = 2_000
private const val MAX_PHOTOS = 100
private const val DEFAULT_PHOTOS = 20
private val SECONDS = 5..3600
private val TYPES = setOf("text", "photos", "memories", "clock", "video")
private val boardJson = Json { ignoreUnknownKeys = true }

private fun DisplaySlide.valid(): Boolean {
    val texts = (title?.length ?: 0) <= MAX_TITLE && (text?.length ?: 0) <= MAX_TEXT
    val source =
        when (type) {
            "photos", "memories" -> libraryId != null
            "video" -> itemId != null
            else -> true
        }
    return type in TYPES && texts && source && (count ?: 1) in 1..MAX_PHOTOS && (seconds ?: SECONDS.first) in SECONDS
}

private fun DisplayBoardRequest.valid() =
    name.trim().length in 1..MAX_BOARD_NAME && seconds in SECONDS && slides.size <= MAX_SLIDES && slides.all { it.valid() }

private fun DisplayBoard.toResponse() =
    DisplayBoardResponse(
        id,
        name,
        runCatching {
            boardJson.decodeFromString<List<DisplaySlide>>(slides)
        }.getOrDefault(emptyList()),
        seconds,
        updatedAt.toString(),
    )

/** Display mode: the admin sets up boards, any signed-in device (TV, a browser on the wall) plays them. */
fun Route.displayRoutes(
    boards: DisplayBoardStore,
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    displayAdminRoutes(boards, auth)
    get("/api/v1/display-boards") {
        call.visibleLibraries(auth, profiles) ?: return@get
        call.respond(boards.list().map { it.toResponse() })
    }
    get("/api/v1/display-boards/{id}/play") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val board = call.parameters["id"]?.toLongOrNull()?.let(boards::get)
        if (board == null) return@get call.notFound("The board does not exist", "board")
        val slides =
            board.toResponse().slides.mapNotNull { slide ->
                val items = slideItems(slide, visible, catalog) ?: return@mapNotNull null
                DisplayPlaySlide(slide.type, slide.title, slide.text, slide.seconds ?: board.seconds, items)
            }
        call.respond(DisplayPlayResponse(board.id, board.name, slides))
    }
}

/** Items of a slide; null = the slide is left out (a library the session does not see, nothing to show). */
private fun slideItems(
    slide: DisplaySlide,
    visible: Set<Long>,
    catalog: CatalogContext,
): List<ItemSummaryResponse>? {
    val memories = catalog.folders?.memories
    val library = slide.libraryId?.takeIf { it in visible }
    val count = slide.count ?: DEFAULT_PHOTOS
    val items =
        when (slide.type) {
            "photos" -> library?.let { memories?.randomPhotos(it, count) }
            "memories" -> library?.let { memories?.onThisDay(it, LocalDate.now(), count)?.flatMap { d -> d.items }?.take(count) }
            "video" ->
                slide.itemId
                    ?.let { catalog.queries.detail(it) }
                    ?.summary
                    ?.takeIf { it.libraryId in visible }
                    ?.let(::listOf)
            else -> emptyList()
        }
    return items?.takeIf { it.isNotEmpty() || slide.type in setOf("text", "clock") }?.map { it.toResponse() }
}

private fun Route.displayAdminRoutes(
    boards: DisplayBoardStore,
    auth: AuthService,
) {
    post("/api/v1/admin/display-boards") {
        auth.requireAdmin(call) ?: return@post
        val body = call.receiveOrNull<DisplayBoardRequest>() ?: return@post
        if (!body.valid()) return@post call.invalidBoard()
        call.respond(
            HttpStatusCode.Created,
            boards.create(body.name.trim(), boardJson.encodeToString(body.slides), body.seconds).toResponse(),
        )
    }
    put("/api/v1/admin/display-boards/{id}") {
        auth.requireAdmin(call) ?: return@put
        val id = call.parameters["id"]?.toLongOrNull() ?: return@put call.notFound("The board does not exist", "board")
        val body = call.receiveOrNull<DisplayBoardRequest>() ?: return@put
        if (!body.valid()) return@put call.invalidBoard()
        if (!boards.update(id, body.name.trim(), boardJson.encodeToString(body.slides), body.seconds)) {
            return@put call.notFound("The board does not exist", "board")
        }
        call.respond(checkNotNull(boards.get(id)).toResponse())
    }
    delete("/api/v1/admin/display-boards/{id}") {
        auth.requireAdmin(call) ?: return@delete
        val id = call.parameters["id"]?.toLongOrNull()
        if (id == null || !boards.delete(id)) return@delete call.notFound("The board does not exist", "board")
        call.respond(HttpStatusCode.NoContent)
    }
}

private suspend fun io.ktor.server.application.ApplicationCall.invalidBoard() =
    respondProblem(HttpStatusCode.BadRequest, "display-board", "Check the board name, times and slides", "slides")
