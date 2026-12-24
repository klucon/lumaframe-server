/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.storage.ItemDetail
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * Context menu actions: right click on the web, long press on mobile, holding OK on TV. The server decides
 * what can be done with a title, channel or programme; the client only renders the menu and runs the action with the existing API.
 */
@Serializable
data class ActionResponse(
    /** play | resume | restart | favorite-add | favorite-remove | mark-played | … (see OpenAPI) */
    val id: String,
    /** A label in the server language; a client with its own translation uses its own. */
    val label: String,
)

internal enum class MenuAction(
    val id: String,
    val cs: String,
    val en: String,
) {
    PLAY("play", "Přehrát", "Play"),
    RESUME("resume", "Pokračovat", "Resume"),
    RESTART("restart", "Přehrát od začátku", "Play from the beginning"),
    WATCH("watch", "Sledovat stanici", "Watch channel"),
    FAVORITE_ADD("favorite-add", "Přidat do oblíbených", "Add to favorites"),
    FAVORITE_REMOVE("favorite-remove", "Odebrat z oblíbených", "Remove from favorites"),
    MARK_PLAYED("mark-played", "Označit jako zhlédnuté", "Mark as watched"),
    MARK_UNPLAYED("mark-unplayed", "Označit jako nezhlédnuté", "Mark as unwatched"),
    REMIND("remind", "Připomenout", "Remind me"),
    FORGET("forget", "Zrušit připomenutí", "Cancel reminder"),
    RECORD("record", "Nahrát", "Record"),
    RECORD_CANCEL("record-cancel", "Zrušit nahrávání", "Cancel recording"),
    RECORD_ALL("record-all", "Nahrávat všechny díly", "Record all episodes"),
    RECORD_ALL_CANCEL("record-all-cancel", "Přestat nahrávat všechny díly", "Stop recording all episodes"),
    OPEN_SERIES("open-series", "Přejít na seriál", "Go to series"),
    SEARCH("search", "Hledat titul", "Search for title"),
    INFO("info", "Zobrazit informace", "Show information"),
    ;

    fun toResponse(language: String) = ActionResponse(id, if (language == "cs") cs else en)
}

/** Title actions by kind and watch state. */
internal fun itemActions(
    detail: ItemDetail,
    played: Boolean,
    resumable: Boolean,
    favorite: Boolean,
): List<MenuAction> {
    val kind = detail.summary.kind
    val video = kind in VIDEO_KINDS && detail.files.isNotEmpty()
    val group = kind in GROUP_KINDS && detail.children.isNotEmpty()
    return buildList {
        if (video && resumable) {
            addAll(listOf(MenuAction.RESUME, MenuAction.RESTART))
        } else if (video || group) {
            add(MenuAction.PLAY)
        }
        // My list holds whole titles, not individual seasons, episodes and tracks.
        if (detail.parentId == null) add(if (favorite) MenuAction.FAVORITE_REMOVE else MenuAction.FAVORITE_ADD)
        if (video || group) add(if (played) MenuAction.MARK_UNPLAYED else MenuAction.MARK_PLAYED)
        if (detail.seriesId != null && detail.seriesId != detail.summary.id) add(MenuAction.OPEN_SERIES)
        add(MenuAction.INFO)
    }
}

internal fun stationActions(
    favorite: Boolean,
    /** Recording the programme currently on; null = recording is not possible. */
    record: RecordState? = null,
): List<MenuAction> =
    listOfNotNull(
        MenuAction.WATCH,
        record?.let { if (it.recorded) MenuAction.RECORD_CANCEL else MenuAction.RECORD },
        if (favorite) MenuAction.FAVORITE_REMOVE else MenuAction.FAVORITE_ADD,
        MenuAction.INFO,
    )

/** Programme actions: a running one can be watched, a future one reminded. */
internal fun programmeActions(
    start: Instant,
    stop: Instant,
    reminded: Boolean,
    now: Instant = Instant.now(),
    /** Recording; null = recording is not possible. */
    record: RecordState? = null,
): List<MenuAction> =
    buildList {
        if (start > now) {
            add(if (reminded) MenuAction.FORGET else MenuAction.REMIND)
        } else if (stop > now) {
            add(MenuAction.WATCH)
        }
        if (record != null && stop > now) {
            add(if (record.recorded) MenuAction.RECORD_CANCEL else MenuAction.RECORD)
            add(if (record.repeated) MenuAction.RECORD_ALL_CANCEL else MenuAction.RECORD_ALL)
        }
        add(MenuAction.SEARCH)
        add(MenuAction.INFO)
    }

/** `?item=ID`, `?station=ID`, or `?station=ID&start=start` for a programme. */
internal fun Route.actionRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/actions") {
        val session = auth.sessionOf(call) ?: return@get call.unauthorized()
        val actions = withContext(Dispatchers.IO) { call.actions(catalog, profiles, session) }
        if (actions == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The item does not exist", "item")
        val language = catalog.language()
        call.respond(actions.map { it.toResponse(language) })
    }
}

private fun ApplicationCall.actions(
    catalog: CatalogContext,
    profiles: ProfileService,
    session: AuthenticatedSession,
): List<MenuAction>? {
    val q = request.queryParameters
    val item = q["item"]?.toLongOrNull()
    val station = q["station"]?.toLongOrNull()
    return when {
        item != null -> forItem(catalog, profiles, session, item)
        station != null -> forStation(catalog, profiles, session, station, q["start"])
        else -> null
    }
}

private fun forItem(
    catalog: CatalogContext,
    profiles: ProfileService,
    session: AuthenticatedSession,
    id: Long,
): List<MenuAction>? {
    val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
    val detail = catalog.queries.detail(id)?.takeIf { it.summary.libraryId in visible } ?: return null
    val (user, profile) = session.user.id to session.profileId
    val data = catalog.userData?.get(user, profile, id)
    val played =
        if (detail.summary.kind == "season") {
            val children = catalog.userData?.getMany(user, profile, detail.children.map { it.id }).orEmpty()
            detail.children.isNotEmpty() && detail.children.all { children[it.id]?.played == true }
        } else {
            data?.played == true
        }
    val favorite = detail.parentId == null && catalog.favorites?.itemIds(user, profile)?.contains(id) == true
    return itemActions(detail, played, resumable = data != null && !data.played && data.positionMs > 0, favorite)
}

@Suppress("ReturnCount") // an invisible channel and a channel without the programme end earlier
private fun forStation(
    catalog: CatalogContext,
    profiles: ProfileService,
    session: AuthenticatedSession,
    id: Long,
    start: String?,
): List<MenuAction>? {
    val live = catalog.live
    val station = live?.let { visibleStations(it, profiles, session) }?.firstOrNull { it.id == id } ?: return null
    val (user, profile) = session.user.id to session.profileId
    if (start == null) {
        val now = Instant.now()
        val airing = station.programmes(programmes(live, listOf(station), now, now.plusSeconds(1))).firstOrNull { it.start <= now }
        val record = airing?.let { recordState(live, session, station, it) }
        return stationActions(catalog.favorites?.stationIds(user, profile)?.contains(id) == true, record)
    }
    return runCatching { Instant.parse(start) }
        .getOrNull()
        ?.let { from -> station.programmes(programmes(live, listOf(station), from, from.plusSeconds(1))).firstOrNull { it.start == from } }
        ?.let { p ->
            val reminded = live.reminders.list(user, profile).any { it.stationId == id && it.start == p.start }
            programmeActions(p.start, p.stop, reminded, record = recordState(live, session, station, p))
        }
}

private val VIDEO_KINDS = setOf("movie", "episode", "video")
private val GROUP_KINDS = setOf("series", "season")
