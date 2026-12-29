/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.extensions.Identification
import cz.klucon.lumaframe.server.extensions.LibraryCheck
import cz.klucon.lumaframe.server.library.Genres
import cz.klucon.lumaframe.server.library.ImageService
import cz.klucon.lumaframe.server.library.ScanService
import cz.klucon.lumaframe.server.library.Subtitles
import cz.klucon.lumaframe.server.library.writer.MediaWriter
import cz.klucon.lumaframe.server.playback.EmbeddedSubtitles
import cz.klucon.lumaframe.server.playback.PlaybackTracker
import cz.klucon.lumaframe.server.playback.TranscodeManager
import cz.klucon.lumaframe.server.storage.BookQueries
import cz.klucon.lumaframe.server.storage.CatalogQueries
import cz.klucon.lumaframe.server.storage.FavoriteStore
import cz.klucon.lumaframe.server.storage.FilmographyEntry
import cz.klucon.lumaframe.server.storage.FilmographyStore
import cz.klucon.lumaframe.server.storage.FolderQueries
import cz.klucon.lumaframe.server.storage.HealthQueries
import cz.klucon.lumaframe.server.storage.ItemDetail
import cz.klucon.lumaframe.server.storage.ItemSort
import cz.klucon.lumaframe.server.storage.ItemSummary
import cz.klucon.lumaframe.server.storage.LibraryCounts
import cz.klucon.lumaframe.server.storage.MediaManagerQueries
import cz.klucon.lumaframe.server.storage.NextUpQueries
import cz.klucon.lumaframe.server.storage.OverrideStore
import cz.klucon.lumaframe.server.storage.PersonStore
import cz.klucon.lumaframe.server.storage.PlaybackHistoryStore
import cz.klucon.lumaframe.server.storage.QueueQueries
import cz.klucon.lumaframe.server.storage.RandomQueries
import cz.klucon.lumaframe.server.storage.RemoteImageStore
import cz.klucon.lumaframe.server.storage.ScanStatus
import cz.klucon.lumaframe.server.storage.SearchQueries
import cz.klucon.lumaframe.server.storage.UserDataStore
import cz.klucon.lumaframe.server.storage.WatchStatsStore
import cz.klucon.lumaframe.server.storage.WritePlanStore
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable

@Serializable
data class ScanResponse(
    val id: Long,
    /** queued | running | done | failed */
    val state: String,
    val filesSeen: Int,
    val itemsFound: Int,
    val itemsRemoved: Int,
    val error: String?,
    val startedAt: String?,
    val finishedAt: String?,
)

@Serializable
data class LibraryCountsResponse(
    val movies: Int,
    val series: Int,
    val episodes: Int,
    val videos: Int,
    val unidentified: Int,
    val audiobooks: Int,
    val artists: Int,
    val albums: Int,
    val tracks: Int,
    val books: Int,
    val photos: Int,
)

/** A library for the main window: item counts and the state of the last scan (progress on the tile). */
@Serializable
data class LibraryCardResponse(
    val id: Long,
    val name: String,
    val type: String,
    val folders: List<String>,
    val counts: LibraryCountsResponse,
    val scan: ScanResponse?,
    /** A library type the scanner cannot handle yet (it stays empty) – the web says so instead of an empty page. */
    val supported: Boolean,
)

internal fun ScanStatus.toResponse() =
    ScanResponse(id, state, filesSeen, itemsFound, itemsRemoved, error, startedAt?.toString(), finishedAt?.toString())

internal fun LibraryCounts?.toResponse() =
    this?.let { LibraryCountsResponse(movies, series, episodes, videos, unidentified, audiobooks, artists, albums, tracks, books, photos) }
        ?: LibraryCountsResponse(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)

/** A change of the library's folders or type = a new scan. */
internal fun rescanIfChanged(
    scans: ScanService?,
    id: Long,
    body: LibraryUpdateRequest,
) {
    if (body.folders != null || body.type != null || body.inbox != null) scans?.request(id)
}

@Serializable
data class HealthProblemResponse(
    /**
     * non-canonical | missing-nfo | missing-poster | mojibake-nfo | nfo-wrong-kind | year-mismatch | orphan-subtitle | no-episodes |
     * unplaced-file | empty-folder
     */
    val code: String,
    val itemId: Long?,
    val title: String?,
    val path: String,
    val detail: String?,
)

@Serializable
data class LibraryHealthResponse(
    val counts: Map<String, Int>,
    val problems: List<HealthProblemResponse>,
    val scannedAt: String?,
)

fun Route.scanRoutes(
    scans: ScanService,
    auth: AuthService,
    health: HealthQueries? = null,
) {
    if (health != null) {
        get("/api/v1/admin/libraries/{id}/health") {
            auth.requireAdmin(call, csrf = false) ?: return@get
            val id =
                call.parameters["id"]?.toLongOrNull()
                    ?: return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The library does not exist", "library")
            val h = health.health(id)
            call.respond(
                LibraryHealthResponse(
                    h.counts,
                    h.problems.map { HealthProblemResponse(it.code, it.itemId, it.title, it.path, it.detail) },
                    h.scannedAt?.toString(),
                ),
            )
        }
    }
    post("/api/v1/admin/libraries/{id}/scan") {
        auth.requireAdmin(call) ?: return@post
        val id = call.parameters["id"]?.toLongOrNull()
        val status = id?.let { runCatching { scans.request(it) }.getOrNull() }
        if (status == null) {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The library does not exist", "library")
        } else {
            call.respond(HttpStatusCode.Accepted, status.toResponse())
        }
    }
}

/** Catalog reading and image thumbnails for clients. */
class CatalogContext(
    val queries: CatalogQueries,
    val images: ImageService,
    /** The server language (cs | en) for canonical genre names. */
    val language: () -> String = { "en" },
    val health: HealthQueries? = null,
    /** Watch state (position, watched). */
    val userData: UserDataStore? = null,
    /** HLS transcoding; null = transcoding disabled (FFmpeg missing). */
    val transcodes: TranscodeManager? = null,
    /** ffprobe for chapters on demand; null = chapters are not available. */
    val ffprobe: String? = null,
    /** Browsing by folders (video libraries). */
    val folders: FolderQueries? = null,
    /** The play queue (library, series, season). */
    val queue: QueueQueries? = null,
    /** Search. */
    val search: SearchQueries? = null,
    /** Subtitles embedded in the video as WebVTT. */
    val embeddedSubtitles: EmbeddedSubtitles? = null,
    /** What is playing right now (Dashboard). */
    val playing: PlaybackTracker = PlaybackTracker(),
    /** Playback history (null = only the live overview). */
    val history: PlaybackHistoryStore? = null,
    /** Watch statistics and Year in review; null = no history database. */
    val watchStats: WatchStatsStore? = history?.let { WatchStatsStore(it.dataSource) },
    /** Own virtual channels; null = no history database. */
    val virtualChannels: cz.klucon.lumaframe.server.storage.VirtualChannelStore? =
        history?.let {
            cz.klucon.lumaframe.server.storage
                .VirtualChannelStore(it.dataSource)
        },
    /** "What is worth watching today?"; null = no history database. */
    val today: cz.klucon.lumaframe.server.storage.TodayQueries? =
        history?.let {
            cz.klucon.lumaframe.server.storage
                .TodayQueries(it.dataSource)
        },
    /** Devices and their playback capabilities; null = no history database. */
    val devices: cz.klucon.lumaframe.server.storage.DeviceStore? =
        history?.let {
            cz.klucon.lumaframe.server.storage
                .DeviceStore(it.dataSource)
        },
    /** Display boards; null = no history database. */
    val displayBoards: cz.klucon.lumaframe.server.storage.DisplayBoardStore? =
        history?.let {
            cz.klucon.lumaframe.server.storage
                .DisplayBoardStore(it.dataSource)
        },
    /** The metadata history of titles; null = disabled. */
    val metadataHistory: cz.klucon.lumaframe.server.storage.MetadataHistoryStore? = null,
    /** Library catalogue export; null = disabled. */
    val libraryExport: cz.klucon.lumaframe.server.storage.LibraryExportQueries? = null,
    /** Next episodes of series. */
    val nextUp: NextUpQueries? = null,
    /** Images downloaded by add-ons – a fallback when the item has none of its own. */
    val remoteImages: RemoteImageStore? = null,
    /** Central people – cast and crew from add-ons. */
    val people: PersonStore? = null,
    /** Random titles and episodes under a series. */
    val random: RandomQueries? = null,
    /** E-books by authors and series. */
    val books: BookQueries? = null,
    /** Live TV; null = disabled. */
    val live: LiveTvContext? = null,
    /** Favourites / My list. */
    val favorites: FavoriteStore? = null,
    /** Photo backup from phones; null = off. */
    val phoneBackup: cz.klucon.lumaframe.server.storage.PhoneBackupStore? = null,
    /** Scene bookmarks; null = off. */
    val bookmarks: cz.klucon.lumaframe.server.storage.SceneBookmarkStore? = null,
    /** User notifications. */
    val notifications: cz.klucon.lumaframe.server.storage.NotificationStore? = null,
    /** Requests for films and series; null = no history database. */
    val requests: cz.klucon.lumaframe.server.storage.MediaRequestStore? =
        history?.let {
            cz.klucon.lumaframe.server.storage
                .MediaRequestStore(it.dataSource)
        },
    /** Song lyrics; null = disabled. */
    val lyrics: cz.klucon.lumaframe.server.extensions.lyrics.TrackLyrics? = null,
    /** Playlists (TV). */
    val playlists: cz.klucon.lumaframe.server.storage.PlaylistStore? = null,
    /** Intros, credits and previews for the player. */
    val extras: PlayerExtras? = null,
    /** Smart collections. */
    val collections: cz.klucon.lumaframe.server.storage.SmartCollectionStore? = null,
    /** Stored filmographies of people. */
    val filmographies: FilmographyStore? = null,
    /** Loading the complete filmography from an add-on: (add-on, person ID) → (language, titles); null = unavailable. */
    val filmography: ((String, String) -> Pair<String, List<FilmographyEntry>>?)? = null,
    /** The Media manager: an overview of title matching. */
    val mediaManager: MediaManagerQueries? = null,
    /** Manual identification of titles; null = no add-ons. */
    val identification: Identification? = null,
    /** Subtitles from add-ons; null = disabled. */
    val subtitles: cz.klucon.lumaframe.server.extensions.subtitles.SubtitleService? = null,
    /** Items of download add-ons, for example watched channels. */
    val downloads: cz.klucon.lumaframe.server.extensions.downloads.DownloadItems? = null,
    /** Manual metadata edits in the Media manager. */
    val overrides: OverrideStore? = null,
    /** The library check in the Media manager. */
    val libraryCheck: LibraryCheck? = null,
    /** Writing NFO files and images in the Media manager. */
    val mediaWriter: MediaWriter? = null,
    val writePlans: WritePlanStore? = null,
    /** Renaming by templates. */
    val renamer: cz.klucon.lumaframe.server.library.renamer.MediaRenamer? = null,
    val renamePlans: cz.klucon.lumaframe.server.storage.RenamePlanStore? = null,
    /** NFO and image proposals from the Media check. */
    val writeProposals: cz.klucon.lumaframe.server.library.writer.WriteProposals? = null,
    /** The layer for the Streamlet module; null = disabled. */
    val streamlet: StreamletContext? = null,
    /** Downloads for the road; null = FFmpeg missing. */
    val offline: cz.klucon.lumaframe.server.playback.OfflineManager? = null,
) {
    /** Playback record: live overview + history + log. */
    val playbackLog: PlaybackLog? = PlaybackLog(playing, history)

    /** The genre name in the server language; an unknown genre carries the original text from the NFO. */
    fun genreName(
        key: String,
        label: String,
    ): String = Genres.CANONICAL[key]?.let { if (language() == "en") it.second else it.first } ?: label
}

@Serializable
data class GenreResponse(
    /** the canonical key (comedy, family …), for unknown ones "x-…" */
    val key: String,
    val name: String,
)

@Serializable
data class LibraryGenreResponse(
    val key: String,
    val name: String,
    val count: Int,
)

@Serializable
data class ItemSummaryResponse(
    val id: Long,
    val libraryId: Long,
    /** movie | series | season | episode | video */
    val kind: String,
    val title: String,
    val year: Int?,
    val season: Int?,
    val episode: Int?,
    val episodeEnd: Int?,
    val identified: Boolean,
    /** The preview URL (poster, otherwise the episode thumbnail); add `?width=` for a thumbnail. */
    val image: String?,
    val episodeCount: Int?,
    val addedAt: String,
    /** IDs in databases (imdb, tmdb, tvdb) for merging titles from several servers. */
    val ids: Map<String, String>,
    /** A wide background image (URL); null = none. */
    val backdrop: String?,
    /** The start of the description (at most 600 characters); the whole one is in the detail. */
    val plot: String?,
    /** Picture width of the best file (badge SD / HD / FHD / 4K / 8K); null = no file or not analysed. */
    val videoWidth: Int?,
    /** SDR, HDR10, HLG, Dolby Vision …; null = unknown. */
    val hdr: String?,
    /** The album artist / spoken word author; null = none. */
    val creator: String?,
    /** File duration (track, episode); null = unknown. */
    val durationMs: Long?,
    val originalTitle: String? = null,
)

@Serializable
data class ItemPageResponse(
    val items: List<ItemSummaryResponse>,
    /** The next page cursor; null = the last page. */
    val nextCursor: String?,
)

@Serializable
data class VideoInfoResponse(
    val codec: String? = null,
    val profile: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val bitDepth: Int? = null,
    val frameRate: Double? = null,
    /** SDR | HDR10 | HLG | Dolby Vision | Dolby Vision + HDR10 … */
    val hdr: String = "SDR",
)

@Serializable
data class AudioInfoResponse(
    val codec: String? = null,
    /** for example "Dolby Digital Plus + Dolby Atmos" */
    val profile: String? = null,
    val channels: Int? = null,
    val language: String? = null,
    val title: String? = null,
    val default: Boolean = false,
)

@Serializable
data class EmbeddedSubtitleResponse(
    val codec: String? = null,
    val language: String? = null,
    val title: String? = null,
    val forced: Boolean = false,
)

/** Technical data of a file from ffprobe. */
@Serializable
data class MediaInfoResponse(
    val container: String? = null,
    val durationMs: Long? = null,
    val bitrate: Long? = null,
    val video: VideoInfoResponse? = null,
    val audio: List<AudioInfoResponse> = emptyList(),
    val subtitles: List<EmbeddedSubtitleResponse> = emptyList(),
    val chapters: Int = 0,
    /** Audio file tags (title, album, artist, composer, genre, date, track, comment …). */
    val tags: Map<String, String> = emptyMap(),
)

@Serializable
data class ItemFileResponse(
    /** For direct play: /api/v1/files/{id}/stream */
    val id: Long,
    val name: String,
    val sizeBytes: Long,
    val version: String?,
    val part: Int,
    /** Technical data; null = the file has not been analysed yet (or the analysis failed). */
    val mediaInfo: MediaInfoResponse? = null,
)

@Serializable
data class PersonResponse(
    /** actor | guest | crew | director | writer | author | narrator | artist */
    val kind: String,
    val name: String,
    val role: String?,
    /** The photo URL (central person or the local .actors folder); null = no photo. */
    val image: String?,
    /** The person page; null = only a name from the NFO. */
    val personId: Long?,
    /** Crew department and job (TMDB: Directing / Director …). */
    val department: String?,
    val job: String?,
)

@Serializable
data class SubtitleResponse(
    val id: Long,
    /** WebVTT for the web player; null = a format we cannot convert (for example SUB). */
    val vtt: String?,
    val name: String,
    val language: String?,
    val forced: Boolean,
    val sdh: Boolean,
    val format: String,
)

@Serializable
data class ItemIssueResponse(
    val code: String,
    val detail: String?,
)

/** Metadata from the NFO; [sources] gives the origin of each field, [locked] the fields protected from being overwritten by a scan. */
@Serializable
data class ItemMetadataResponse(
    val genres: List<GenreResponse>,
    val tags: List<String>,
    val studios: List<String>,
    val countries: List<String>,
    val tagline: String?,
    val runtimeMinutes: Int?,
    val certification: String?,
    val premiered: String?,
    val collection: String?,
    val rating: Double?,
    val ratings: Map<String, Double>,
    val sources: Map<String, String>,
    val locked: List<String>,
    /** Position in a series (for books). */
    val collectionIndex: Double? = null,
    /** The book language (ISO 639-1). */
    val language: String? = null,
    /** A photo: capture date (local time from EXIF), camera and dimensions "WxH". */
    val taken: String? = null,
    val camera: String? = null,
    val dimensions: String? = null,
    /** The source of the shown description from an enrichment add-on (e.g. wikipedia) and a link – the licence requires attribution. */
    val plotSource: String? = null,
    val plotUrl: String? = null,
)

@Serializable
data class ItemDetailResponse(
    val item: ItemSummaryResponse,
    val parentId: Long?,
    val seriesId: Long?,
    val seriesTitle: String?,
    val originalTitle: String?,
    val plot: String?,
    /** nfo | filename */
    val metadataFrom: String,
    val ids: Map<String, String>,
    /** image kind → URL (poster, fanart, logo, landscape, thumb) */
    val images: Map<String, String>,
    val files: List<ItemFileResponse>,
    val children: List<ItemSummaryResponse>,
    val metadata: ItemMetadataResponse,
    val people: List<PersonResponse>,
    val subtitles: List<SubtitleResponse>,
    val issues: List<ItemIssueResponse>,
    /** Watch state for the signed-in account and profile; null = not played yet. */
    val userData: UserDataResponse? = null,
    /** Watch state of the children (season episodes) by ID; only items someone has already played. */
    val childrenUserData: Map<String, UserDataResponse> = emptyMap(),
    /** In My list of the signed-in user and profile. */
    val favorite: Boolean = false,
)

internal fun imageUrl(
    id: Long,
    kind: String,
) = "/api/v1/items/$id/images/$kind"

internal fun ItemSummary.toResponse() =
    ItemSummaryResponse(
        id,
        libraryId,
        kind,
        title,
        year,
        season,
        episode,
        episodeEnd,
        identified,
        image?.let {
            imageUrl(id, it)
        },
        episodeCount,
        addedAt.toString(),
        ids,
        backdrop?.let { imageUrl(id, it) },
        plot,
        videoWidth,
        hdr,
        creator,
        durationMs,
        originalTitle,
    )

private fun ItemDetail.toResponse(catalog: CatalogContext) =
    ItemDetailResponse(
        summary.toResponse(),
        parentId,
        seriesId,
        seriesTitle,
        originalTitle,
        plot,
        metadataFrom,
        ids,
        images.associateWith { imageUrl(summary.id, it) },
        files.map { ItemFileResponse(it.id, it.name, it.sizeBytes, it.version, it.part, it.mediaInfo?.let(::mediaInfo)) },
        children.map { it.toResponse() },
        metadata(fields, genres.map { (key, label) -> GenreResponse(key, catalog.genreName(key, label)) }, plot),
        people.map {
            PersonResponse(
                it.kind,
                it.name,
                it.role,
                when {
                    it.personId != null && it.hasPhoto -> "/api/v1/people/${it.personId}/image"
                    it.hasImage -> "/api/v1/items/${summary.id}/people/${it.kind}/${it.ord}/image"
                    else -> null
                },
                it.personId,
                it.department,
                it.job,
            )
        },
        subtitles.map {
            val vtt = if (it.format in Subtitles.CONVERTIBLE) "/api/v1/subtitles/${it.id}.vtt" else null
            SubtitleResponse(it.id, vtt, it.name, it.language, it.forced, it.sdh, it.format)
        },
        issues.map { ItemIssueResponse(it.key, it.value) },
    )

/** Libraries the session may see (account ∩ profile); without sign-in it answers 401 and returns null. */
internal suspend fun ApplicationCall.visibleLibraries(
    auth: AuthService,
    profiles: ProfileService,
): Set<Long>? {
    val session = auth.sessionOf(this)
    if (session == null) {
        respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        return null
    }
    return profiles.visibleLibraries(session).map { it.id }.toSet()
}

fun Route.catalogRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    catalog.people?.let { personRoutes(catalog, it, profiles, auth) }
    catalog.random?.let { randomRoutes(it, profiles, auth) }
    catalog.live?.let {
        it.streams.vaapiDevice = catalog.transcodes?.hardwareDevice
        liveTvRoutes(it, profiles, auth)
        radioRoutes(it, profiles, auth)
    }
    get("/api/v1/libraries/{id}/items") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it in visible }
        if (id == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The library does not exist", "library")
        val q = call.request.queryParameters
        val kinds =
            q["kind"]
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it in TOP_KINDS }
                ?.toSet()
                ?.takeIf { it.isNotEmpty() }
        val sort = if (q["sort"] == "added") ItemSort.ADDED else ItemSort.TITLE
        val limit = q["limit"]?.toIntOrNull()?.coerceIn(1, MAX_PAGE) ?: DEFAULT_PAGE
        val page = catalog.queries.page(id, kinds, sort, q["cursor"], limit, q["genre"]?.takeIf { it.isNotBlank() })
        call.respond(ItemPageResponse(page.items.map { it.toResponse() }, page.nextCursor))
    }
    get("/api/v1/libraries/{id}/genres") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it in visible }
        if (id == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The library does not exist", "library")
        call.respond(catalog.queries.genres(id).map { LibraryGenreResponse(it.key, catalog.genreName(it.key, it.label), it.count) })
    }
    get("/api/v1/recent") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val limit =
            call.request.queryParameters["limit"]
                ?.toIntOrNull()
                ?.coerceIn(1, MAX_PAGE) ?: RECENT
        call.respond(if (visible.isEmpty()) emptyList() else catalog.queries.recent(visible, limit).map { it.toResponse() })
    }
    itemRoutes(catalog, profiles, auth)
    userListRoutes(catalog, profiles, auth)
    actionRoutes(catalog, profiles, auth)
    collectionRoutes(catalog, profiles, auth)
    folderRoute(catalog, profiles, auth)
    timelineRoutes(catalog, profiles, auth)
    memoriesRoutes(catalog, profiles, auth)
    lettersRoute(catalog, profiles, auth)
    catalog.libraryExport?.let { libraryExportRoutes(it, profiles, auth) }
    queueRoute(catalog, profiles, auth)
    searchRoute(catalog, profiles, auth)
    nextUpRoute(catalog, profiles, auth)
    adminPlaybackRoutes(catalog, auth)
}

private fun Route.itemRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    bookRoutes(catalog.books, profiles, auth)
    get("/api/v1/items/{id}") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val detail =
            call.parameters["id"]
                ?.toLongOrNull()
                ?.let { catalog.queries.detail(it) }
                ?.takeIf { it.summary.libraryId in visible }
        if (detail ==
            null
        ) {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The item does not exist", "item")
        } else {
            val session = auth.sessionOf(call)
            val data = session?.let { s -> catalog.userData?.get(s.user.id, s.profileId, detail.summary.id) }
            val children =
                session?.let { s -> catalog.userData?.getMany(s.user.id, s.profileId, detail.children.map { it.id }) }.orEmpty()
            call.respond(
                detail.toResponse(catalog).copy(
                    userData = data?.toResponse(),
                    childrenUserData = children.map { (id, d) -> id.toString() to d.toResponse() }.toMap(),
                    favorite =
                        session?.let { s ->
                            catalog.favorites?.itemIds(s.user.id, s.profileId)?.contains(detail.summary.id)
                        } == true,
                ),
            )
        }
    }
    get("/api/v1/items/{id}/people/{kind}/{ord}/image") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val p = call.parameters
        val found =
            p["id"]
                ?.toLongOrNull()
                ?.let { id ->
                    p["ord"]?.toIntOrNull()?.let { catalog.queries.personImagePath(id, p["kind"].orEmpty(), it) }
                }?.takeIf { it.first in visible }
        call.serveImage(catalog, found?.second, call.request.queryParameters["width"]?.toIntOrNull())
    }
    get("/api/v1/items/{id}/images/{kind}") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()
        val kind = call.parameters["kind"].orEmpty()
        val width = call.request.queryParameters["width"]?.toIntOrNull()
        val own = id?.let { catalog.queries.imagePath(it, kind) }?.takeIf { it.first in visible }
        // The item's own image (folder, embedded cover) wins; otherwise the add-on image.
        val path =
            own?.second?.takeIf { catalog.images.serveStored(it, null) != null }
                ?: id?.let { catalog.remoteImages?.path(it, kind) }?.takeIf { it.first in visible }?.second
        call.serveImage(catalog, path, width)
    }
}

/** Sends the image (or a thumbnail) with an ETag and 304; the path comes only from the catalog index. */
internal suspend fun ApplicationCall.serveImage(
    catalog: CatalogContext,
    path: String?,
    width: Int?,
) {
    val image = path?.let { catalog.images.serveStored(it, width) }
    if (image == null) return respondProblem(HttpStatusCode.NotFound, "not-found", "The image does not exist", "image")
    val etag = "\"${image.tag}\""
    response.header(HttpHeaders.ETag, etag)
    response.header(HttpHeaders.CacheControl, "private, max-age=3600")
    if (request.header(HttpHeaders.IfNoneMatch) == etag) respond(HttpStatusCode.NotModified) else respondFile(image.path.toFile())
}

internal val TOP_KINDS = setOf("movie", "series", "video", "audiobook", "artist", "album", "book", "photo")
private const val DEFAULT_PAGE = 50
private const val MAX_PAGE = 200
private const val RECENT = 20
