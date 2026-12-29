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
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.external.AddonProviderFailure
import cz.klucon.lumaframe.server.extensions.live.LiveGuide
import cz.klucon.lumaframe.server.extensions.live.LiveLogos
import cz.klucon.lumaframe.server.extensions.live.LiveStations
import cz.klucon.lumaframe.server.extensions.live.LiveTvService
import cz.klucon.lumaframe.server.extensions.live.StationView
import cz.klucon.lumaframe.server.playback.FfmpegFeatures
import cz.klucon.lumaframe.server.playback.LiveBusyException
import cz.klucon.lumaframe.server.playback.LiveCodecs
import cz.klucon.lumaframe.server.playback.LiveStreamManager
import cz.klucon.lumaframe.server.playback.Transcode
import cz.klucon.lumaframe.server.playback.viewOwner
import cz.klucon.lumaframe.server.storage.LiveCategory
import cz.klucon.lumaframe.server.storage.LiveChannel
import cz.klucon.lumaframe.server.storage.LiveCheckStore
import cz.klucon.lumaframe.server.storage.LiveGuideStore
import cz.klucon.lumaframe.server.storage.LiveProgramme
import cz.klucon.lumaframe.server.storage.LiveReminderStore
import cz.klucon.lumaframe.server.storage.LiveStationStore
import cz.klucon.lumaframe.server.storage.LiveTvStore
import cz.klucon.lumaframe.server.storage.RecordingStore
import cz.klucon.lumaframe.server.storage.SetupStore
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import javax.sql.DataSource

/** Live TV: the add-on on the server, channels and playback. */
class LiveTvContext(
    val service: LiveTvService,
    val streams: LiveStreamManager,
    val logos: LiveLogos,
    val guide: LiveGuide,
    val codecs: LiveCodecs,
    val stations: LiveStations,
    ffprobe: String? = null,
) {
    /** Live TV over DASH without remuxing. */
    val dash = LiveDashSessions()

    /** A provider outage based on viewer failures. */
    val outages = LiveOutages()

    /** Internet radio relayed without transcoding (big test 28. 12.). */
    val radio = RadioRelay()

    /** Programme reminders. */
    val reminders = LiveReminderStore(stations.store.dataSource)

    /** Live programme ↔ the viewer's library. */
    val library =
        LiveLibraryMatcher(
            cz.klucon.lumaframe.server.storage
                .StreamletQueries(stations.store.dataSource),
        )

    /** Channel watching time for statistics. */
    val watch =
        LiveWatchLog(
            cz.klucon.lumaframe.server.storage
                .WatchStatsStore(stations.store.dataSource),
        )

    /** Source check. */
    val checker = LiveChecker(service, stations, streams, LiveCheckStore(stations.store.dataSource))

    /** Programme recording. */
    val recorder =
        LiveRecorder(
            service,
            stations,
            streams,
            RecordingStore(stations.store.dataSource),
            RecordingSettings(SetupStore(stations.store.dataSource)),
            ffprobe,
        )

    /** Manual channel guide and reset to the default state. */
    val overrides =
        cz.klucon.lumaframe.server.storage
            .LiveStationOverrides(stations.store.dataSource)

    companion object {
        private val log = LoggerFactory.getLogger(LiveTvContext::class.java)

        /** Live TV on top of the add-on registry; FFmpeg [ffmpeg] (a path or a command in PATH) remuxes streams to HLS. */
        fun create(
            registry: ExtensionRegistry,
            dataSource: DataSource,
            ffmpeg: String,
            cacheDir: Path,
            ffprobe: String? = null,
        ): LiveTvContext {
            val path = Path.of(ffmpeg)
            val found =
                Files.isExecutable(path) ||
                    System
                        .getenv("PATH")
                        .orEmpty()
                        .split(':')
                        .any { Files.isExecutable(Path.of(it, ffmpeg)) }
            val streams = LiveStreamManager(if (found) FfmpegFeatures(ffmpeg, tonemapx = false, zscale = false) else null, cacheDir)
            streams.start()
            Runtime.getRuntime().addShutdownHook(Thread { streams.stopAll() })
            val service = LiveTvService(registry, LiveTvStore(dataSource))
            // The guide is refreshed by a scheduled task and at the administrator's request.
            val guide =
                LiveGuide(
                    service,
                    LiveGuideStore(dataSource),
                    cacheDir,
                    cz.klucon.lumaframe.server.storage
                        .LiveGuideChannelStore(dataSource),
                )
            val stations = LiveStations(service, LiveStationStore(dataSource))
            // Sources without a channel (first start with channels) are assigned right away – existing edits are kept.
            runCatching { stations.store.unassignedAddons().forEach { stations.assign(it) } }
                .onFailure { log.warn("Assigning channels at startup failed: {}", it.message) }
            return LiveTvContext(
                service,
                streams,
                LiveLogos(cacheDir),
                guide,
                LiveCodecs(ffprobe),
                stations,
                ffprobe,
            ).also { it.checker.start() }
        }
    }
}

@Serializable
data class LiveAddonResponse(
    val id: String,
    val name: String,
)

@Serializable
data class LiveCategoryResponse(
    val id: String,
    val name: String,
    val customName: String?,
    val enabled: Boolean,
    val channels: Int,
)

@Serializable
data class LiveChannelResponse(
    val id: Long,
    val addonId: String,
    val name: String,
    val originalName: String,
    val number: Int?,
    val categoryId: String?,
    val categoryName: String?,
    /** The logo through the server (`/api/v1/live/channels/{id}/logo`), null = no logo. */
    val logo: String?,
    val epgId: String?,
    val hidden: Boolean,
    val missing: Boolean,
    /** The last source check: no source of the channel broadcasts. */
    val offAir: Boolean = false,
    /** Channel categories for viewers: the administrator's custom categories, otherwise one provider category. */
    val categories: List<LiveChannelCategory> = emptyList(),
    /** Radio: the audio of each source in playback order (codec, kb/s) for choosing the quality; null for live TV. */
    val audio: List<LiveAudioResponse>? = null,
)

/** The audio of a radio station source; null values = unknown. */
@Serializable
data class LiveAudioResponse(
    val codec: String?,
    val bitrate: Int?,
)

/** A category in the channel list; [position] = the order of a custom category, null for a provider category. */
@Serializable
data class LiveChannelCategory(
    val id: String,
    val name: String,
    val position: Int? = null,
)

@Serializable
data class LiveCountResponse(
    val count: Int,
)

@Serializable
data class LiveCategoryRequest(
    val enabled: Boolean? = null,
    val customName: String? = null,
)

/** Enabling or disabling categories in bulk. */
@Serializable
data class LiveCategoriesRequest(
    val ids: List<String>,
    val enabled: Boolean,
)

@Serializable
data class LiveChannelRequest(
    val customName: String? = null,
    val customNumber: Int? = null,
    /** For a channel source: a disabled source. */
    val hidden: Boolean? = null,
    /** Moving the source to a channel; 0 = split into its own new channel. */
    val stationId: Long? = null,
    /** The source order within the channel (smaller first); 0 = automatic. */
    val priority: Int? = null,
    /** The source's audio language, ISO 639 code; empty text = not specified. */
    val audioLanguage: String? = null,
    /** Source content verification: ok / unsure / wrong; empty text = unverified. */
    val verdict: String? = null,
    /** The channel actually broadcast; empty text = remove. */
    val realName: String? = null,
    val note: String? = null,
)

@Serializable
data class LivePlayResponse(
    val session: String,
    val playlist: String,
    /** The order of the used channel source (from 0) and the number of sources – after a failure the client tries `?source=next`. */
    val source: Int,
    val sources: Int,
    /** hls = an HLS playlist from the server (FFmpeg), dash = a DASH manifest through the server (only on request `?dash=1`). */
    val protocol: String = "hls",
    /** The audio language of the used source and the languages the channel offers (`?language=`). */
    val language: String? = null,
    val languages: List<String> = emptyList(),
    /** The channel's sources in playback order (index = `?source=`) for manual selection in the player. */
    val sourceList: List<LiveSourceOption> = emptyList(),
)

internal fun LiveCategory.toResponse() = LiveCategoryResponse(id, name, customName, enabled, channels)

internal fun LiveChannel.toResponse() =
    LiveChannelResponse(
        id,
        addonId,
        title,
        name,
        displayNumber,
        categoryId,
        categoryName,
        // The logo is served per channel; a provider channel has no address of its own here.
        null,
        epgId,
        hidden,
        missing,
    )

fun Route.liveTvRoutes(
    live: LiveTvContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    live.watch.programmes = LibraryProgrammeWatch(live, profiles)
    liveAdminRoutes(live, auth)
    liveGuideRoutes(live, profiles, auth)
    liveLibraryRoutes(live, profiles, auth)
    liveReminderRoutes(live, profiles, auth)
    recordingRoutes(live, profiles, auth)
    get("/api/v1/live/channels") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        if (profiles
                .visibleLibraries(
                    session,
                ).none { it.type == LibraryType.LIVE_TV }
        ) {
            return@get call.respond(emptyList<LiveChannelResponse>())
        }
        call.respond(live.stations.visible(live.service.addons().map { it.id }).map { it.toResponse() })
    }
    channelLogoRoute(live, profiles, auth)
    livePlayRoutes(live, profiles, auth)
}

private fun Route.livePlayRoutes(
    live: LiveTvContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    post("/api/v1/live/channels/{id}/play") {
        val session = auth.requireSessionWithCsrf(call) ?: return@post
        val station =
            call.parameters["id"]
                ?.toLongOrNull()
                ?.let { live.stations.visibleStation(it, live.playableAddons(profiles, session), live.radioAddons()) }
        when {
            station == null -> call.respondProblem(HttpStatusCode.NotFound, "not-found", "The channel does not exist", "channel")
            !live.streams.available ->
                call.respondProblem(
                    HttpStatusCode.ServiceUnavailable,
                    "transcode-unavailable",
                    "Playback is not available (FFmpeg is missing)",
                )
            else -> {
                live.watch.started(liveOwner(call), session, station.id, station.station.customName ?: station.station.name, station.epgIds)
                call.play(live, station.playback(call.request.queryParameters["language"]))
            }
        }
    }
    liveFileRoute(live, auth)
    liveDashRoutes(live.dash, { live.checker.playing(it) }, live.watch::heartbeat, live.watch::stopped)
    delete("/api/v1/live/{session}") {
        auth.requireSessionWithCsrf(call) ?: return@delete
        live.watch.stopped(liveOwner(call))
        live.streams.close(call.parameters["session"].orEmpty(), liveOwner(call))
        call.respond(HttpStatusCode.NoContent)
    }
}

/**
 * Playing a channel: the source by order from `?source=` (default the first); when the provider does not hand out the
 * source's stream, the next one is tried. After a playback failure the client asks for the next source itself.
 */
private suspend fun ApplicationCall.play(
    live: LiveTvContext,
    station: StationView,
) {
    val first = (request.queryParameters["source"]?.toIntOrNull() ?: 0).coerceIn(0, station.sources.size - 1)
    var failure: AddonProviderFailure? = null
    for (index in first until station.sources.size) {
        try {
            return play(live, station, index)
        } catch (e: AddonProviderFailure) {
            failure = e
            station.sources[index].takeIf { it.check?.status == "ok" }?.let { live.outages.failed(it.addonId, it.channelId) }
        }
    }
    val code = failure?.code ?: "stream-unavailable"
    respondProblem(HttpStatusCode.BadGateway, "addon-response", liveMessage(code), code)
}

private suspend fun ApplicationCall.play(
    live: LiveTvContext,
    station: StationView,
    index: Int,
) {
    val channel = station.sources[index]
    // MultiView: the window (?view=0–3) is its own viewer, so the windows do not take the stream from one another.
    val owner = viewOwner(liveOwner(this), request.queryParameters["view"]?.toIntOrNull()?.coerceIn(0, MAX_VIEW) ?: 0)
    try {
        val dash = request.queryParameters["dash"] == "1" && request.queryParameters["width"] == null
        val source = withContext(Dispatchers.IO) { live.service.stream(channel, dash) }
        if (source.protocol == "dash") {
            live.outages.ok(channel.addonId) // the provider handed out the stream, no outage
            return playDash(live, owner, source, channel.addonId, station to index)
        }
        // Video is sent unchanged; transcoding to H.264 only when the client could not play it and asks for it (?transcode=1).
        // The selected quality (?width=) is transcoding with the highest picture width.
        val width = request.queryParameters["width"]?.toIntOrNull()?.coerceIn(MIN_WIDTH, MAX_WIDTH)
        val transcode = if (width != null || request.queryParameters["transcode"] == "1") Transcode(width) else null
        live.dash.leave(owner)
        val stream =
            live.streams.open(
                owner,
                "${channel.addonId}:${channel.channelId}" + transcode?.let { ":h264" + (it.maxWidth ?: "") }.orEmpty(),
                channel.addonId,
                source.url,
                source.maxConnections,
                transcode = transcode,
                userAgent = source.userAgent,
                // Track selection: audio and subtitles by order from the input header (GET …/tracks).
                audio = request.queryParameters["audio"]?.toIntOrNull()?.coerceIn(0, MAX_TRACK) ?: 0,
                subtitle = request.queryParameters["subtitle"]?.toIntOrNull()?.coerceIn(0, MAX_TRACK),
            )
        // Time shift: only a client that asks for it gets a long segment playlist.
        stream.allowShift(owner, request.queryParameters["shift"] == "1")
        stream.confirmWhenPlaying(channel.id, expected = channel.check?.status == "ok")
        respond(
            LivePlayResponse(
                stream.id,
                "/api/v1/live/${stream.id}/$MASTER",
                index,
                station.sources.size,
                "hls",
                channel.audioLanguage,
                station.languages,
                station.sourceOptions(),
            ),
        )
    } catch (_: LiveBusyException) {
        val recording = live.streams.active().any { it.provider == channel.addonId && it.recorded }
        respondProblem(
            HttpStatusCode.ServiceUnavailable,
            "live-busy",
            if (recording) {
                "The connection to the provider is in use because a recording is running."
            } else {
                "All connections to the provider are in use. Stop watching another channel."
            },
            if (recording) "recording" else "stream-limit",
        )
    }
}

private fun Route.liveAdminRoutes(
    live: LiveTvContext,
    auth: AuthService,
) {
    val service = live.service
    get("/api/v1/admin/live/addons") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(service.addons().map { LiveAddonResponse(it.id, it.name) })
    }
    get("/api/v1/admin/live/{addon}/categories") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(service.store.categories(call.parameters["addon"].orEmpty()).map { it.toResponse() })
    }
    put("/api/v1/admin/live/{addon}/categories") {
        auth.requireAdmin(call) ?: return@put
        val body = call.receiveOrNull<LiveCategoriesRequest>() ?: return@put
        call.respond(
            LiveCountResponse(service.store.setCategoriesEnabled(call.parameters["addon"].orEmpty(), body.ids, body.enabled)),
        )
    }
    put("/api/v1/admin/live/{addon}/categories/{category}") {
        auth.requireAdmin(call) ?: return@put
        val body = call.receiveOrNull<LiveCategoryRequest>() ?: return@put
        val ok =
            service.store.updateCategory(
                call.parameters["addon"].orEmpty(),
                call.parameters["category"].orEmpty(),
                body.enabled,
                body.customName?.trim()?.take(MAX_NAME),
            )
        if (ok) {
            call.respond(
                HttpStatusCode.NoContent,
            )
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The category does not exist")
        }
    }
    liveSyncRoute(live, auth)
    liveChannelAdminRoutes(live, auth)
    liveStationAdminRoutes(live, auth)
    liveSwapRoutes(live, auth)
    liveAdminGuideRoutes(live, auth)
    liveGroupRoutes(live, auth)
}

private fun Route.liveSyncRoute(
    live: LiveTvContext,
    auth: AuthService,
) {
    val service = live.service
    post("/api/v1/admin/live/{addon}/{what}/sync") {
        auth.requireAdmin(call) ?: return@post
        val addon = call.parameters["addon"].orEmpty()
        val what = call.parameters["what"]
        try {
            val count =
                withContext(Dispatchers.IO) {
                    when (what) {
                        "categories" -> service.syncCategories(addon)
                        "channels" -> service.syncChannels(addon).also { live.stations.assign(addon) }
                        "guide" -> live.guide.refresh(addon)
                        else -> null
                    }
                }
            if (count ==
                null
            ) {
                call.respondProblem(HttpStatusCode.NotFound, "not-found", "Unknown synchronisation")
            } else {
                call.respond(LiveCountResponse(count))
            }
        } catch (e: AddonProviderFailure) {
            call.respondProblem(HttpStatusCode.BadGateway, "addon-response", liveMessage(e.code), e.code)
        } catch (e: IllegalArgumentException) {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", e.message ?: "The live TV add-on is not enabled", "addon")
        }
    }
}

internal fun liveMessage(code: String): String =
    when (code) {
        "provider-auth" -> "The provider rejected the sign-in. Check the address, name and password in the add-on settings."
        "provider-account" -> "The provider account is not active."
        "stream-unavailable" -> "The provider offers no stream for this channel or it leads to another address than in the settings."
        "addon-transport" -> "The connection to the isolated add-on failed."
        "guide-invalid" -> "The provider guide is not valid XMLTV (not even gzipped)."
        else -> "The live TV provider rejected the request or did not respond."
    }

internal fun liveOwner(call: ApplicationCall): String = call.sessionToken()?.let { AuthService.tokenHash(it) } ?: ""

internal const val MAX_NAME = 200
internal const val MAX_NUMBER = 99_999

internal const val MASTER = "master.m3u8"
private const val MAX_TRACK = 31
private const val MAX_VIEW = 3

private const val MIN_WIDTH = 320
private const val MAX_WIDTH = 3840

/**
 * #443: a programme watched on live TV is marked watched in the library – only for an exact match in the libraries the
 * viewer (profile) can see, and only when it is not watched yet.
 */
internal class LibraryProgrammeWatch(
    private val live: LiveTvContext,
    private val profiles: ProfileService,
) : LiveProgrammeWatch {
    private val userData =
        cz.klucon.lumaframe.server.storage
            .UserDataStore(live.stations.store.dataSource)

    override fun onAir(
        epgIds: List<String>,
        at: Instant,
    ): LiveProgramme? {
        val byEpg =
            live.guide.store
                .programmes(epgIds.toSet(), at, at.plusSeconds(1))
                .groupBy { it.epgId }
        return mergeGuides(epgIds.map { byEpg[it].orEmpty() }).firstOrNull { !at.isBefore(it.start) && at.isBefore(it.stop) }
    }

    override fun watched(
        session: AuthenticatedSession,
        programme: LiveProgramme,
    ) {
        val libraries = profiles.visibleLibraries(session).filter { it.type != LibraryType.LIVE_TV }.map { it.id }
        val item = live.library.match(libraries, programme) ?: return
        if (userData.get(session.user.id, session.profileId, item)?.played == true) return
        userData.setPlayed(session.user.id, session.profileId, item, true)
    }
}

/** The logo of a channel or radio station. */
private fun Route.channelLogoRoute(
    live: LiveTvContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/live/channels/{id}/logo") {
        val session =
            auth.sessionOf(call) ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        // The administrator sees the logos of all channels and sources; a viewer only of visible channels, with access to live TV
        // (or to the Radio library for radio stations).
        val admin = session.user.role == Role.ADMIN && session.profileId == null
        val addons =
            if (admin) {
                (live.service.addons() + live.service.addons(radio = true)).map { it.id }
            } else {
                live.playableAddons(
                    profiles,
                    session,
                )
            }
        val station =
            call.parameters["id"]
                ?.toLongOrNull()
                ?.takeIf { addons.isNotEmpty() }
                ?.let { id ->
                    (if (admin) live.stations.all(addons) else live.stations.visible(addons, live.radioAddons())).firstOrNull {
                        it.id ==
                            id
                    }
                }
        // The logo of one source (?source=) for selection in the admin; else the custom uploaded one, or the selected / first source's.
        val source =
            call.request.queryParameters["source"]
                ?.toLongOrNull()
                ?.takeIf { admin }
        val custom =
            if (source == null &&
                station?.station?.customLogo != null
            ) {
                withContext(Dispatchers.IO) { live.overrides.customLogo(station.id) }
            } else {
                null
            }
        if (custom != null) {
            call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
            call.response.header("X-Content-Type-Options", "nosniff")
            return@get call.respondBytes(custom.first, ContentType.parse(custom.second))
        }
        val url = if (source != null) station?.sources?.firstOrNull { it.id == source }?.logo else station?.logo
        val logo = url?.let { withContext(Dispatchers.IO) { live.logos.logo(it) } }
        if (logo == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The channel logo is not available", "logo")
        call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.respond(LocalFileContent(logo.first.toFile(), ContentType.parse(logo.second)))
    }
}
