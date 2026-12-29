/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.storage.DeviceInfo
import cz.klucon.lumaframe.server.storage.DeviceStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One real playback test of the device (, client diagnostics). */
@Serializable
data class DeviceTestResult(
    /**
     * video:h264 | video:hevc | video:av1 | video:vp9 | audio:<codec> | 4k | hdr10 | dolby-vision
     * | refresh-rate | multiview:2 | multiview:4
     */
    val test: String,
    val ok: Boolean,
    val detail: String? = null,
)

/** The device's own report: what it is and how its playback tests went. */
@Serializable
data class DeviceReportRequest(
    val name: String? = null,
    val model: String? = null,
    val os: String? = null,
    val app: String? = null,
    val tests: List<DeviceTestResult> = emptyList(),
    /** Recommended number of players at once (MultiView). */
    val maxStreams: Int? = null,
    /** Recommended maximum quality, for example 2160p, 1080p. */
    val maxQuality: String? = null,
)

@Serializable
data class DeviceDeclaredResponse(
    val containers: List<String>,
    val videoCodecs: List<String>,
    val audioCodecs: List<String>,
    val maxWidth: Int?,
    val hdr: Boolean,
    val dolbyVision: Boolean,
)

@Serializable
data class DeviceReportResponse(
    val name: String?,
    val model: String?,
    val os: String?,
    val app: String?,
    val tests: List<DeviceTestResult>,
    val maxStreams: Int?,
    val maxQuality: String?,
    val at: String?,
)

@Serializable
data class DeviceResponse(
    val declared: DeviceDeclaredResponse?,
    val report: DeviceReportResponse?,
)

private val deviceJson = Json { ignoreUnknownKeys = true }
private const val MAX_TESTS = 50
private const val MAX_TEXT = 200
private const val MAX_STREAMS = 16
private const val FULL_HD = 1920

internal fun DeviceInfo.toResponse(): DeviceResponse {
    val declared = declared?.let { runCatching { deviceJson.decodeFromString<DeviceDeclaredResponse>(it) }.getOrNull() }
    val report =
        report?.let { runCatching { deviceJson.decodeFromString<DeviceReportRequest>(it) }.getOrNull() }?.let {
            DeviceReportResponse(it.name, it.model, it.os, it.app, it.tests, it.maxStreams, it.maxQuality, reportAt?.toString())
        }
    return DeviceResponse(declared, report)
}

private fun DeviceReportRequest.valid(): Boolean {
    val texts = listOfNotNull(name, model, os, app, maxQuality) + tests.flatMap { listOfNotNull(it.test, it.detail) }
    return tests.size <= MAX_TESTS && texts.all { it.length <= MAX_TEXT } && (maxStreams ?: 1) in 1..MAX_STREAMS
}

/**
 * The playback offer adjusted by the device's real tests: a codec or a feature that failed the test on this device
 * is not offered even when the device declares it, so the server converts instead of sending a stream that does not play.
 */
internal fun PlaybackRequest.adjustedBy(tests: List<DeviceTestResult>): PlaybackRequest {
    val failed = tests.filterNot { it.ok }.map { it.test.lowercase() }.toSet()
    if (failed.isEmpty()) return this
    return copy(
        videoCodecs = videoCodecs.filterNot { "video:${it.lowercase()}" in failed },
        audioCodecs = audioCodecs.filterNot { "audio:${it.lowercase()}" in failed },
        maxWidth = if ("4k" in failed) minOf(maxWidth ?: FULL_HD, FULL_HD) else maxWidth,
        hdr = hdr && "hdr10" !in failed,
        dolbyVision = dolbyVision && "dolby-vision" !in failed,
    )
}

/** Records what the device declared and returns the request adjusted by its playback tests. */
internal fun ApplicationCall.deviceAdjusted(
    devices: DeviceStore?,
    body: PlaybackRequest,
): PlaybackRequest {
    val token = devices?.let { sessionToken() } ?: return body
    val hash = AuthService.tokenHash(token)
    val declared = DeviceDeclaredResponse(body.containers, body.videoCodecs, body.audioCodecs, body.maxWidth, body.hdr, body.dolbyVision)
    runCatching { devices.declare(hash, deviceJson.encodeToString(declared)) }
    val tests =
        runCatching { devices.get(hash)?.report?.let { deviceJson.decodeFromString<DeviceReportRequest>(it).tests } }.getOrNull()
    return tests?.let(body::adjustedBy) ?: body
}

/** The device manager: the client reports its playback tests, the admin sees them in Devices. */
fun Route.deviceRoutes(
    devices: DeviceStore,
    auth: AuthService,
) {
    get("/api/v1/devices/current") {
        if (auth.sessionOf(call) == null) {
            return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        }
        val info = call.sessionToken()?.let { devices.get(AuthService.tokenHash(it)) }
        call.respond(info?.toResponse() ?: DeviceResponse(null, null))
    }
    post("/api/v1/devices/current") {
        auth.requireSessionWithCsrf(call) ?: return@post
        val body = call.receiveOrNull<DeviceReportRequest>() ?: return@post
        if (!body.valid()) {
            return@post call.respondProblem(HttpStatusCode.BadRequest, "device-report", "The device report is too large", "tests")
        }
        call.sessionToken()?.let { devices.report(AuthService.tokenHash(it), deviceJson.encodeToString(body)) }
        call.respond(HttpStatusCode.NoContent)
    }
}
