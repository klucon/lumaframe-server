/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.library.ClientCapabilities
import cz.klucon.lumaframe.server.library.FileTech
import cz.klucon.lumaframe.server.library.PlaybackDecider
import cz.klucon.lumaframe.server.library.PlaybackMode
import cz.klucon.lumaframe.server.library.Subtitles
import cz.klucon.lumaframe.server.storage.UserDataStore
import cz.klucon.lumaframe.server.storage.UserItemData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
data class UserDataResponse(
    val positionMs: Long,
    val durationMs: Long?,
    val played: Boolean,
    val playCount: Int,
    val lastPlayedAt: String,
)

@Serializable
data class ProgressRequest(
    val positionMs: Long,
    val durationMs: Long? = null,
    /** Playback quality from the player (totals since the start of watching); the TV client does not send it yet. */
    val stats: PlaybackStatsRequest? = null,
    /** The player state for webhook events: playing | paused | stopped; null = playing. */
    val state: String? = null,
)

@Serializable
data class PlaybackStatsRequest(
    /** From start to the first frame. */
    val startupMs: Int? = null,
    /** How many times and how long it buffered (without seeking). */
    val stalls: Int = 0,
    val stallMs: Long = 0,
    val droppedFrames: Int = 0,
    /** The connection speed estimate (hls.js). */
    val bandwidthKbps: Int? = null,
    val error: String? = null,
)

@Serializable
data class PlayedRequest(
    val played: Boolean,
)

/** What the client can play directly (codecs and containers in lower case as in ffprobe: h264, hevc, aac, eac3 …). */
@Serializable
data class PlaybackRequest(
    val containers: List<String> = emptyList(),
    val videoCodecs: List<String> = emptyList(),
    val audioCodecs: List<String> = emptyList(),
    val maxWidth: Int? = null,
    val hdr: Boolean = false,
    val dolbyVision: Boolean = false,
    val languages: List<String> = emptyList(),
    /** Only for transcoding: the start in ms (remuxing starts from this position). */
    val startMs: Long = 0,
    /** Only for transcoding: the selected audio track (order among the file's audio tracks); null = by language. */
    val audioTrack: Int? = null,
    /** Only for transcoding: transcode the video too, even if it could be copied (the client did not play the remuxed stream). */
    val transcode: Boolean = false,
)

/** Contents of a book for the reader. */
@Serializable
data class BookContentsResponse(
    /** epub | cbz | pdf */
    val format: String,
    /** EPUB chapters in reading order; each opens at `/api/v1/files/{id}/book/part/{chapter}`. */
    val chapters: List<String>,
    /** CBZ pages at `/api/v1/files/{id}/book/page/{n}`, counted from 0. */
    val pages: Int,
    val rightToLeft: Boolean,
    /** EPUB: the table of contents (big test 27. 12.); empty when the book has none. */
    val toc: List<BookTocResponse>,
)

/** A table of contents entry: [chapter] = index in chapters, [anchor] = the fragment within it, [level] from 0. */
@Serializable
data class BookTocResponse(
    val title: String,
    val chapter: Int,
    val anchor: String?,
    val level: Int,
)

@Serializable
data class PlaybackDecisionResponse(
    /** direct | remux | transcode | unknown (the file has not been analysed yet) */
    val mode: String,
    /** container, video-codec, audio-codec, resolution, hdr, not-analyzed */
    val reasons: List<String>,
    /** The index of the audio track (among audio tracks) suitable for the client; null = none supported. */
    val audioTrack: Int?,
    /** The address for direct play; null when remuxing or transcoding is needed. */
    val streamUrl: String?,
)

@Serializable
data class HlsSessionResponse(
    val session: String,
    /** The HLS segment playlist for the player. */
    val playlistUrl: String,
    /** remux (the video is copied) | transcode */
    val mode: String,
    /** The stream start in ms relative to the title (for remuxing by startMs, for transcoding 0 – seeking goes through segments). */
    val startMs: Long,
)

@Serializable
data class ContinueResponse(
    val item: ItemSummaryResponse,
    /** The series title for an episode. */
    val seriesTitle: String?,
    val positionMs: Long,
    val durationMs: Long?,
)

private fun MediaInfoResponse.toTech() =
    FileTech(container, video?.codec, video?.width, video?.hdr ?: "SDR", audio.map { it.codec to it.language })

internal fun PlaybackRequest.toCapabilities() =
    ClientCapabilities(
        containers.map { it.lowercase() }.toSet(),
        videoCodecs.map { it.lowercase() }.toSet(),
        audioCodecs.map { it.lowercase() }.toSet(),
        maxWidth,
        hdr,
        dolbyVision,
        languages,
    )

internal fun UserItemData.toResponse() = UserDataResponse(positionMs, durationMs, played, playCount, lastPlayedAt.toString())

/** `?download=1` on a stream: save as a file (e-books); the name with diacritics per RFC 6266. */
internal fun attachment(name: String): String {
    val ascii = name.map { if (it.code in ASCII_PRINTABLE && it != '"' && it != '\\') it else '_' }.joinToString("")
    val encoded =
        java.net.URLEncoder
            .encode(name, Charsets.UTF_8)
            .replace("+", "%20")
    return "attachment; filename=\"$ascii\"; filename*=UTF-8''$encoded"
}

private val ASCII_PRINTABLE = 0x20..0x7e

/** The content type for direct play by extension; the browser decides by it whether it can play the file. */
internal fun videoType(path: String): ContentType =
    when (path.substringAfterLast('.').lowercase()) {
        "mp4", "m4v" -> ContentType("video", "mp4")
        "webm" -> ContentType("video", "webm")
        "mkv" -> ContentType("video", "x-matroska")
        "mov" -> ContentType("video", "quicktime")
        "avi" -> ContentType("video", "x-msvideo")
        "ts", "m2ts", "mts" -> ContentType("video", "mp2t")
        "ogv" -> ContentType("video", "ogg")
        else -> BOOK_TYPES[path.substringAfterLast('.').lowercase()] ?: ContentType.Application.OctetStream
    }

private val BOOK_TYPES =
    mapOf(
        "epub" to ContentType("application", "epub+zip"),
        "pdf" to ContentType.Application.Pdf,
        "cbz" to ContentType("application", "vnd.comicbook+zip"),
        "mobi" to ContentType("application", "x-mobipocket-ebook"),
        "azw" to ContentType("application", "x-mobipocket-ebook"),
        "azw3" to ContentType("application", "x-mobipocket-ebook"),
        "fb2" to ContentType("application", "x-fictionbook+xml"),
        "djvu" to ContentType("image", "vnd.djvu"),
    )

/**
 * Direct play: the file is streamed without transcoding with HTTP Range support (seeking in the player),
 * position and watched state are stored per profile.
 */
fun Route.playbackRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    val store = catalog.userData ?: return
    streamRoute(catalog, profiles, auth)
    progressRoutes(catalog, profiles, auth, store)
    chapterRoute(catalog, profiles, auth)
    decisionRoute(catalog, profiles, auth)
    catalog.devices?.let { deviceRoutes(it, auth) }
    bookRoutes(catalog, profiles, auth)
    catalog.displayBoards?.let { displayRoutes(it, catalog, profiles, auth) }
    get("/api/v1/subtitles/{name}") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
        val id = call.parameters["name"]?.removeSuffix(".vtt")?.toLongOrNull()
        val path = id?.let { catalog.queries.subtitlePath(it) }?.takeIf { it.first in visible }?.second
        val vtt =
            path?.let {
                runCatching {
                    Subtitles.toVtt(
                        java.nio.file.Path
                            .of(it),
                    )
                }.getOrNull()
            }
        if (vtt == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The subtitles do not exist", "subtitles")
        call.respondText(vtt, ContentType("text", "vtt").withCharset(Charsets.UTF_8))
    }
    get("/api/v1/continue") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        // ?library= (big test 27. 12.): only one library – the Continue row at the top of each library
        val library = call.request.queryParameters["library"]?.toLongOrNull()
        val visible = profiles.visibleLibraries(session).map { it.id }.filter { library == null || it == library }
        val limit =
            call.request.queryParameters["limit"]
                ?.toIntOrNull()
                ?.coerceIn(1, MAX_CONTINUE) ?: DEFAULT_CONTINUE
        val rows =
            if (visible.isEmpty()) {
                emptyList()
            } else {
                catalog.queries.continueWatching(
                    session.user.id,
                    session.profileId,
                    visible,
                    limit,
                )
            }
        call.respond(rows.map { (item, series, progress) -> ContinueResponse(item.toResponse(), series, progress.first, progress.second) })
    }
}

/** The decision on the playback mode of a file for the client's capabilities. */
private fun Route.decisionRoute(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    post("/api/v1/files/{id}/playback") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val body =
            call.receiveOrNull<PlaybackRequest>()?.withProfileLanguage { profiles.preferences.get(session) }?.let {
                call.deviceAdjusted(catalog.devices, it)
            } ?: return@post
        val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
        val fileId = call.parameters["id"]?.toLongOrNull()
        val info = fileId?.let { catalog.queries.fileInfo(it) }?.takeIf { it.first in visible }
        if (fileId == null ||
            info == null
        ) {
            return@post call.respondProblem(HttpStatusCode.NotFound, "not-found", "The file does not exist", "file")
        }
        val decision = PlaybackDecider.decide(info.second?.let(::mediaInfo)?.toTech(), body.toCapabilities())
        call.respond(
            PlaybackDecisionResponse(
                decision.mode.name.lowercase(),
                decision.reasons,
                decision.audioTrack,
                if (decision.mode == PlaybackMode.DIRECT) "/api/v1/files/$fileId/stream" else null,
            ),
        )
    }
}

/** An item visible to the session, otherwise it answers 404 and returns null. */
private suspend fun ApplicationCall.visibleItem(
    catalog: CatalogContext,
    profiles: ProfileService,
    session: AuthenticatedSession,
): Long? {
    val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
    val item = parameters["id"]?.toLongOrNull()?.let { catalog.queries.detail(it) }?.takeIf { it.summary.libraryId in visible }
    if (item == null) respondProblem(HttpStatusCode.NotFound, "not-found", "The item does not exist", "item")
    return item?.summary?.id
}

private fun Route.progressRoutes(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
    store: UserDataStore,
) {
    put("/api/v1/items/{id}/progress") {
        val session = auth.requireSessionWithCsrf(call) ?: return@put
        val body = call.receiveOrNull<ProgressRequest>() ?: return@put
        val id = call.visibleItem(catalog, profiles, session) ?: return@put
        val saved = store.saveProgress(session.user.id, session.profileId, id, body.positionMs, body.durationMs)
        call.sessionToken()?.let { token -> catalog.playbackLog?.progress(AuthService.tokenHash(token), session, id, body) }
        call.respond(saved.toResponse())
    }
    // Remove from Continue watching (big test 27. 12.): the position goes back to the start, watched stays as it was.
    delete("/api/v1/items/{id}/progress") {
        val session = auth.requireSessionWithCsrf(call) ?: return@delete
        val id = call.visibleItem(catalog, profiles, session) ?: return@delete
        call.respond(store.saveProgress(session.user.id, session.profileId, id, 0, null).toResponse())
    }
    post("/api/v1/items/{id}/played") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val body = call.receiveOrNull<PlayedRequest>() ?: return@post
        val id = call.visibleItem(catalog, profiles, session) ?: return@post
        // A series and season: mark (unmark) all episodes too.
        catalog.random?.episodes(id)?.forEach { store.setPlayed(session.user.id, session.profileId, it, body.played) }
        call.respond(store.setPlayed(session.user.id, session.profileId, id, body.played).toResponse())
    }
}

private const val DEFAULT_CONTINUE = 20
private const val MAX_CONTINUE = 100

/** The file without transcoding (a player with HTTP Range), with `?download=1` for download. */
private fun Route.streamRoute(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/files/{id}/stream") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
        val file =
            call.parameters["id"]
                ?.toLongOrNull()
                ?.let { catalog.queries.filePath(it) }
                ?.takeIf { it.first in visible }
                ?.second
                ?.let(::File)
        if (file == null ||
            !file.isFile
        ) {
            return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The file does not exist", "file")
        }
        call.response.header(HttpHeaders.CacheControl, "private, no-transform")
        if (call.request.queryParameters["download"] == "1") call.response.header(HttpHeaders.ContentDisposition, attachment(file.name))
        call.respond(LocalFileContent(file, videoType(file.name)))
    }
}
