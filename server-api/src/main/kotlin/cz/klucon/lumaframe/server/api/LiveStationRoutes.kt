/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.extensions.live.StationView
import cz.klucon.lumaframe.server.storage.LiveChannel
import cz.klucon.lumaframe.server.storage.LiveChannelChange
import cz.klucon.lumaframe.server.storage.LiveReview
import cz.klucon.lumaframe.server.storage.LiveStationChange
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable
import java.util.Base64

/** A channel source in the admin: a provider channel. */
@Serializable
data class LiveSourceResponse(
    val id: Long,
    val addonId: String,
    val name: String,
    val categoryName: String?,
    val epgId: String?,
    /** A disabled source (skipped during playback). */
    val hidden: Boolean,
    val missing: Boolean,
    /** Assigned manually – synchronisation does not move it. */
    val pinned: Boolean,
    val priority: Int?,
    /** The last check: ok / stall / dead, null = unchecked. */
    val checkStatus: String?,
    val checkCodec: String?,
    val checkWidth: Int?,
    val checkHeight: Int?,
    val checkedAt: String?,
    /** The source logo through the server (channel logo selection), null = the source has no logo. */
    val logo: String? = null,
    /** Audio language set by the administrator, null = not specified. */
    val audioLanguage: String? = null,
    /** Content verification: ok / unsure / wrong, null = unverified. */
    val verdict: String? = null,
    /** The channel the source actually broadcasts. */
    val realName: String? = null,
    val note: String? = null,
    val reviewedAt: String? = null,
)

/** A channel in the admin with sources in playback order. */
@Serializable
data class LiveStationResponse(
    val id: Long,
    val name: String,
    /** The automatically cleaned name (a custom name wins). */
    val autoName: String,
    val number: Int?,
    val hidden: Boolean,
    val logo: String?,
    val sources: List<LiveSourceResponse>,
    /** The check found no broadcasting source (only a badge, not hidden from viewers). */
    val offAir: Boolean,
    /** A manual check is waiting or running. */
    val checking: Boolean = false,
    /** The source whose logo the administrator selected; null = automatic. */
    val logoSource: Long? = null,
    /** The channel has a custom uploaded logo. */
    val customLogo: Boolean = false,
    /** Custom categories of the channel. */
    val groups: List<Long> = emptyList(),
)

/**
 * The channel logo: [image] = a custom image (base64, PNG/JPEG/WebP), otherwise the logo of the source [sourceId];
 * without both = automatic (the first source with a logo).
 */
@Serializable
data class LiveStationLogoRequest(
    val sourceId: Long? = null,
    val image: String? = null,
)

/** A channel edit; an empty name / number 0 = remove the custom value. */
@Serializable
data class LiveStationRequest(
    val customName: String? = null,
    val customNumber: Int? = null,
    val hidden: Boolean? = null,
)

/** A proposal to merge channels of different add-ons with the same key. */
@Serializable
data class LiveProposalResponse(
    val stations: List<LiveStationResponse>,
)

/** A decision on a proposal: `accept` = merge into the first channel, otherwise reject the proposal. */
@Serializable
data class LiveProposalRequest(
    val stationIds: List<Long> = emptyList(),
    val accept: Boolean? = null,
)

/** Channels for viewers in channel form (id = channel; logo and guide from the first source that has them). */
internal fun StationView.toResponse() =
    LiveChannelResponse(
        id,
        main.addonId,
        station.title,
        station.name,
        station.customNumber,
        // Older apps know only one category: they get the first custom one.
        viewerCategories().firstOrNull()?.id,
        viewerCategories().firstOrNull()?.name,
        stationLogoUrl(),
        epgIds.firstOrNull(),
        station.hidden,
        false,
        // For viewers only channels where no source broadcasts (not "stalls").
        sources.isNotEmpty() && sources.all { it.check?.status == "dead" },
        viewerCategories(),
    )

private fun StationView.viewerCategories(): List<LiveChannelCategory> =
    if (groups.isNotEmpty()) {
        groups.map { LiveChannelCategory("own-${it.id}", it.name, it.position) }
    } else {
        listOfNotNull(main.categoryId?.let { LiveChannelCategory(it, main.categoryName ?: it) })
    }

internal fun StationView.toAdminResponse(checking: Boolean = false) =
    LiveStationResponse(
        id,
        station.title,
        station.name,
        station.customNumber,
        station.hidden,
        stationLogoUrl(),
        sources.map { it.toSourceResponse(id) },
        offAir,
        checking,
        station.logoChannel?.takeIf { lc -> sources.any { it.id == lc } },
        station.customLogo != null,
        groups.map { it.id },
    )

/** The channel logo address: a custom uploaded logo wins over the source logo. */
internal fun StationView.stationLogoUrl(): String? = station.customLogo?.let { logoUrl(id, "custom:$it") } ?: logo?.let { logoUrl(id, it) }

/**
 * The channel logo address with a hash of the source logo: the browser keeps logos cached for a day and channel numbers
 * overlap with earlier provider channel numbers – without the hash it would show another channel's logo.
 */
internal fun logoUrl(
    station: Long,
    logo: String,
): String = "/api/v1/live/channels/$station/logo?v=" + Integer.toHexString(logo.hashCode())

private fun LiveChannel.toSourceResponse(station: Long) =
    LiveSourceResponse(
        id,
        addonId,
        name,
        categoryName,
        epgId,
        hidden,
        missing,
        pinned,
        priority,
        check?.status,
        check?.codec,
        check?.width,
        check?.height,
        check?.at?.toString(),
        logo?.let { "/api/v1/live/channels/$station/logo?source=$id&v=" + Integer.toHexString(it.hashCode()) },
        audioLanguage,
        review.verdict,
        review.realName,
        review.note,
        review.at?.toString(),
    )

internal fun Route.liveChannelAdminRoutes(
    live: LiveTvContext,
    auth: AuthService,
) {
    val service = live.service
    get("/api/v1/admin/live/{addon}/channels") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(service.store.channels(listOf(call.parameters["addon"].orEmpty()), all = true).map { it.toResponse() })
    }
    put("/api/v1/admin/live/channels/{id}") {
        auth.requireAdmin(call) ?: return@put
        val body = call.receiveOrNull<LiveChannelRequest>() ?: return@put
        val id = call.parameters["id"]?.toLongOrNull()
        val language = body.audioLanguage?.trim()?.lowercase()
        if (language != null && !LANGUAGE.matches(language)) {
            return@put call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Invalid language code", "language")
        }
        val review = LiveReview(body.verdict, body.realName?.trim()?.take(MAX_NAME), body.note?.trim()?.take(MAX_NOTE))
        if (review.verdict != null && review.verdict !in VERDICTS) {
            return@put call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Invalid verification result", "verdict")
        }
        val change =
            LiveChannelChange(
                body.customName?.trim()?.take(MAX_NAME),
                body.customNumber?.coerceIn(0, MAX_NUMBER),
                body.hidden,
                language,
            )
        if (id != null && service.store.updateChannel(id, change)) {
            service.store.review(id, review)
            body.priority?.let { live.stations.store.setPriority(id, it.takeIf { p -> p > 0 }) }
            body.stationId?.let { target -> live.stations.store.moveSource(id, target.takeIf { it > 0 }) }
            call.respond(HttpStatusCode.NoContent)
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The channel does not exist", "channel")
        }
    }
}

/** Channel management: the list with sources, channel edits and merge proposals between add-ons. */
internal fun Route.liveStationAdminRoutes(
    live: LiveTvContext,
    auth: AuthService,
) {
    val addons = { live.service.addons().map { it.id } }
    get("/api/v1/admin/live/stations") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val queued = live.checker.queued()
        call.respond(live.stations.all(addons()).map { it.toAdminResponse(it.id in queued) })
    }
    put("/api/v1/admin/live/stations/{id}") {
        auth.requireAdmin(call) ?: return@put
        val body = call.receiveOrNull<LiveStationRequest>() ?: return@put
        val change =
            LiveStationChange(
                body.customName?.trim()?.take(MAX_NAME),
                body.customNumber?.coerceIn(0, MAX_NUMBER),
                body.hidden,
            )
        val id = call.parameters["id"]?.toLongOrNull()
        if (id != null && live.stations.store.update(id, change)) {
            call.respond(HttpStatusCode.NoContent)
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The channel does not exist", "station")
        }
    }
    liveCheckRoute(live, auth)
    liveLogoRoute(live, auth)
    get("/api/v1/admin/live/proposals") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(live.stations.proposals(addons()).map { group -> LiveProposalResponse(group.map { it.toAdminResponse() }) })
    }
    post("/api/v1/admin/live/proposals") {
        auth.requireAdmin(call) ?: return@post
        val body = call.receiveOrNull<LiveProposalRequest>() ?: return@post
        val known =
            live.stations
                .all(addons())
                .map { it.id }
                .toSet()
        val ids = body.stationIds.distinct().filter { it in known }
        when {
            ids.size < 2 -> call.respondProblem(HttpStatusCode.BadRequest, "invalid", "Select at least two channels", "stations")
            body.accept == true -> {
                live.stations.store.merge(ids.first(), ids.drop(1))
                call.respond(HttpStatusCode.NoContent)
            }
            else -> {
                live.stations.store.dismiss(ids)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

/** A manual check of a channel's sources – runs in the background. */
private fun Route.liveCheckRoute(
    live: LiveTvContext,
    auth: AuthService,
) {
    post("/api/v1/admin/live/stations/{id}/check") {
        auth.requireAdmin(call) ?: return@post
        val count =
            try {
                call.parameters["id"]?.toLongOrNull()?.let { live.checker.checkStation(it) }
            } catch (_: LiveCheckBusyException) {
                return@post call.respondProblem(
                    HttpStatusCode.Conflict,
                    "live-busy",
                    "All connections to the provider are held by viewers. Start the check after watching ends.",
                    "stream-limit",
                )
            }
        if (count == null) {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The channel does not exist or FFmpeg is missing", "station")
        } else {
            call.respond(HttpStatusCode.Accepted, LiveCountResponse(count))
        }
    }
}

/** The channel logo: a custom image, the logo of the selected source, or automatic. */
private fun Route.liveLogoRoute(
    live: LiveTvContext,
    auth: AuthService,
) {
    put("/api/v1/admin/live/stations/{id}/logo") {
        auth.requireAdmin(call) ?: return@put
        val body = call.receiveOrNull<LiveStationLogoRequest>() ?: return@put
        val station =
            call.parameters["id"]?.toLongOrNull()?.let { id ->
                live.stations.all(live.service.addons().map { it.id }).firstOrNull { it.id == id }
            } ?: return@put call.respondProblem(HttpStatusCode.NotFound, "not-found", "The channel does not exist", "station")
        val image = body.image?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() ?: ByteArray(0) }
        val type = image?.let(StationLogo::type)
        when {
            image != null && (type == null || image.size > StationLogo.MAX_BYTES) ->
                call.respondProblem(HttpStatusCode.BadRequest, "invalid-image", "The logo must be PNG, JPEG or WebP up to 512 kB", "image")
            image != null -> {
                live.overrides.setCustomLogo(station.id, image, type!!)
                call.respond(HttpStatusCode.NoContent)
            }
            body.sourceId != null && station.sources.none { it.id == body.sourceId } ->
                call.respondProblem(HttpStatusCode.BadRequest, "invalid", "The source does not belong to the channel", "sourceId")
            else -> {
                live.overrides.setLogoChannel(station.id, body.sourceId)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

/** A custom channel logo: the type by the first bytes (not by extension or header), no SVG (it could carry a script). */
internal object StationLogo {
    const val MAX_BYTES = 512 * 1024

    fun type(image: ByteArray): String? {
        fun at(
            offset: Int,
            magic: String,
        ) = image.size >= offset + magic.length && String(image, offset, magic.length, Charsets.ISO_8859_1) == magic
        return when {
            at(0, PNG) -> "image/png"
            at(0, JPEG) -> "image/jpeg"
            at(0, RIFF) && at(WEBP_OFFSET, WEBP) -> "image/webp"
            else -> null
        }
    }

    private const val PNG = "\u0089PNG\r\n\u001a\n"
    private const val JPEG = "\u00ff\u00d8\u00ff"
    private const val RIFF = "RIFF"
    private const val WEBP = "WEBP"
    private const val WEBP_OFFSET = 8
}

/** An ISO 639 language code (cs, en, slk); empty = remove. */
private val VERDICTS = setOf("", "ok", "unsure", "wrong")
private const val MAX_NOTE = 1000
private val LANGUAGE = Regex("^(?:[a-z]{2,3})?$")
