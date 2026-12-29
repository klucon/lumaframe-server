/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.domain.Role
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
    EVENING_ADD("evening-add", "Přidat do mého večera", "Add to my evening"),
    EVENING_REMOVE("evening-remove", "Odebrat z mého večera", "Remove from my evening"),
    RECORD("record", "Nahrát", "Record"),
    RECORD_CANCEL("record-cancel", "Zrušit nahrávání", "Cancel recording"),
    RECORD_ALL("record-all", "Nahrávat všechny díly", "Record all episodes"),
    RECORD_ALL_CANCEL("record-all-cancel", "Přestat nahrávat všechny díly", "Stop recording all episodes"),
    OPEN_SERIES("open-series", "Přejít na seriál", "Go to series"),
    SEARCH("search", "Hledat titul", "Search for title"),
    INFO("info", "Zobrazit informace", "Show information"),

    // Big test 27. 12. (like Emby): only with `extended=1`, so that older clients do not get ids they do not know.
    CONTINUE_REMOVE("continue-remove", "Odebrat z Pokračovat", "Remove from Continue watching"),
    PLAY_FROM_HERE("play-from-here", "Přehrát vše odsud", "Play all from here"),
    CAST("cast", "Přehrát na…", "Play on…"),
    TOGETHER("together", "Sledovat společně", "Watch together"),
    OPEN_SEASON("open-season", "Přejít na řadu", "Go to season"),
    MEDIA_INFO("media-info", "Informace o médiu", "Media information"),
    DOWNLOAD("download", "Stáhnout", "Download"),

    // Administrators only (the main profile of an administrator account).
    EDIT_METADATA("edit-metadata", "Upravit metadata", "Edit metadata"),
    METADATA_HISTORY("metadata-history", "Historie změn metadat", "Metadata history"),
    IDENTIFY("identify", "Identifikovat", "Identify"),
    REFRESH_METADATA("refresh-metadata", "Obnovit metadata", "Refresh metadata"),
    SUBTITLES("subtitles", "Hledat titulky", "Search for subtitles"),
    UNIDENTIFY("unidentify", "Odebrat identifikaci", "Remove identification"),
    LOCK_METADATA("lock-metadata", "Zamknout metadata", "Lock metadata"),
    UNLOCK_METADATA("unlock-metadata", "Odemknout metadata", "Unlock metadata"),
    OPEN_MEDIA_MANAGER("open-media-manager", "Otevřít ve Správci médií", "Open in the Media manager"),
    ;

    fun toResponse(language: String) = ActionResponse(id, if (language == "cs") cs else en)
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
    /** My TV evening: the reminder switches to the channel by itself. */
    evening: Boolean = false,
): List<MenuAction> =
    buildList {
        if (start > now) {
            add(if (reminded) MenuAction.FORGET else MenuAction.REMIND)
            add(if (evening) MenuAction.EVENING_REMOVE else MenuAction.EVENING_ADD)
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
        item != null -> forItem(catalog, profiles, session, item, q["extended"] == "1")
        station != null -> forStation(catalog, profiles, session, station, q["start"])
        else -> null
    }
}

private fun forItem(
    catalog: CatalogContext,
    profiles: ProfileService,
    session: AuthenticatedSession,
    id: Long,
    extended: Boolean,
): List<MenuAction>? {
    val libraries = profiles.visibleLibraries(session)
    val detail = catalog.queries.detail(id)?.takeIf { d -> libraries.any { it.id == d.summary.libraryId } } ?: return null
    val admin = extended && session.manages()
    val flags = if (admin) catalog.queries.menuFlags(id) else null
    val type = libraries.firstOrNull { it.id == detail.summary.libraryId }?.type
    val scope = MenuScope(extended, admin, manual = flags?.first == true, locked = flags?.second == true, managed = type in MANAGED)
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
    return itemActions(detail, played, resumable = data != null && !data.played && data.positionMs > 0, favorite, scope)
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
            val reminder = live.reminders.list(user, profile).firstOrNull { it.stationId == id && it.start == p.start }
            programmeActions(
                p.start,
                p.stop,
                reminder != null,
                record = recordState(live, session, station, p),
                evening =
                    reminder?.autoSwitch == true,
            )
        }
}

/** The same condition as [requireAdmin]: an administrator account in its main profile. */
private fun AuthenticatedSession.manages() = user.role == Role.ADMIN && isOwner

private val MANAGED = setOf(LibraryType.MOVIES, LibraryType.SHOWS, LibraryType.MIXED)
