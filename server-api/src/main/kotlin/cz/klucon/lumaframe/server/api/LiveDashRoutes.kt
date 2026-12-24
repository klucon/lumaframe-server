/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.extensions.live.PublicAddress
import cz.klucon.lumaframe.server.extensions.live.StationView
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

private val DASH_CLIENT: HttpClient =
    HttpClient
        .newBuilder()
        .connectTimeout(Duration.ofSeconds(DASH_CONNECT_SECONDS))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

private const val DASH_CONNECT_SECONDS = 10L
private const val DASH_READ_SECONDS = 20L
private const val DASH_MAX_MANIFEST = 2 * 1024 * 1024
private const val DASH_MAX_SEGMENT = 32 * 1024 * 1024
private const val DASH_MAX_REDIRECTS = 5
private val DASH_REDIRECTS = setOf(301, 302, 303, 307, 308)
private val DASH_TYPE = ContentType("application", "dash+xml")

/** The session manifest path for the client. */
internal fun dashManifestPath(id: String) = "/api/v1/live/dash/$id/manifest.mpd"

/**
 * Live TV over DASH: the provider's manifest and segments through the server. The session ID is the only authorization (players
 * download segments without sign-in, just like VOD tickets); the client never sees the provider's addresses.
 */
internal fun Route.liveDashRoutes(
    sessions: LiveDashSessions,
    onPlaying: (Long) -> Unit = {},
    /** A manifest refresh = the viewer keeps watching. */
    onManifest: (String) -> Unit = {},
    /** The end of a viewer's watching (session hash) – live TV history. */
    onStopped: (String) -> Unit = {},
) {
    get("/api/v1/live/dash/{id}/manifest.mpd") {
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        val session = sessions.get(call.parameters["id"].orEmpty()) ?: return@get call.dashGone()
        onManifest(session.owner)
        val prefix = "/api/v1/live/dash/${session.id}/b/"
        val manifest =
            withContext(Dispatchers.IO) {
                fetchUpstream(session, session.manifest, DASH_MAX_MANIFEST)?.let { (bytes, url) ->
                    runCatching { DashManifest.rewrite(bytes.toString(Charsets.UTF_8), URI(url), prefix, session::register) }.getOrNull()
                }
            }
                ?: return@get call.respondProblem(
                    HttpStatusCode.BadGateway,
                    "live-failed",
                    "The provider did not hand out the channel manifest",
                    "start",
                )
        call.respondText(manifest, DASH_TYPE)
    }
    get("/api/v1/live/dash/{id}/b/{base}/{path...}") {
        val session = sessions.get(call.parameters["id"].orEmpty()) ?: return@get call.dashGone()
        val path =
            call.parameters
                .getAll("path")
                .orEmpty()
                .joinToString("/")
        val query =
            call.request.local.uri
                .substringAfter('?', "")
                .ifEmpty { null }
        val target =
            session.target(call.parameters["base"].orEmpty(), path, query)
                ?: return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The segment does not exist", "segment")
        val segment = withContext(Dispatchers.IO) { fetchUpstream(session, target, DASH_MAX_SEGMENT) }
        if (segment == null) {
            call.respondProblem(HttpStatusCode.BadGateway, "live-failed", "The provider did not hand out the segment", "segment")
        } else {
            session.unconfirmed.getAndSet(null)?.let { id -> withContext(Dispatchers.IO) { onPlaying(id) } }
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondBytes(segment.first, segment.third ?: ContentType.Application.OctetStream)
        }
    }
    delete("/api/v1/live/dash/{id}") {
        // Only the session owner may end it.
        val owner = liveOwner(call)
        val session = sessions.get(call.parameters["id"].orEmpty())
        if (session != null && owner.isNotEmpty() && session.owner == owner) {
            sessions.close(session.id)
            onStopped(owner)
        }
        call.respond(HttpStatusCode.NoContent)
    }
}

private suspend fun io.ktor.server.application.ApplicationCall.dashGone() =
    respondProblem(HttpStatusCode.NotFound, "not-found", "The live stream does not exist or has ended", "live")

/**
 * A download from the provider with its User-Agent; redirects only to the same server or a public address. Returns
 * the data, the final address and the type; null = an error (the exception text may contain an address with a token – not passed on).
 */
private fun fetchUpstream(
    session: LiveDashSessions.Session,
    url: String,
    limit: Int,
    hops: Int = 0,
): Triple<ByteArray, String, ContentType?>? {
    val response = url.takeIf { hops <= DASH_MAX_REDIRECTS && allowed(session, it) }?.let { send(session, it) }
    val location =
        response
            ?.takeIf { it.statusCode() in DASH_REDIRECTS }
            ?.headers()
            ?.firstValue(HttpHeaders.Location)
            ?.orElse(null)
    return when {
        response == null -> null
        location != null -> {
            response.body().close()
            runCatching { URI(url).resolve(location).toString() }.getOrNull()?.let { fetchUpstream(session, it, limit, hops + 1) }
        }
        else -> read(response, url, limit)
    }
}

private fun send(
    session: LiveDashSessions.Session,
    url: String,
): HttpResponse<java.io.InputStream>? {
    val request =
        HttpRequest
            .newBuilder(URI(url))
            .timeout(Duration.ofSeconds(DASH_READ_SECONDS))
            .header("User-Agent", session.userAgent ?: "Lumaframe")
            .GET()
            .build()
    return runCatching { DASH_CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream()) }.getOrNull()
}

private fun read(
    response: HttpResponse<java.io.InputStream>,
    url: String,
    limit: Int,
): Triple<ByteArray, String, ContentType?>? {
    val bytes = response.body().use { it.readNBytes(limit + 1) }
    val type =
        response
            .headers()
            .firstValue(HttpHeaders.ContentType)
            .orElse(null)
            ?.let { runCatching { ContentType.parse(it) }.getOrNull() }
    return if (response.statusCode() == HttpStatusCode.OK.value && bytes.size <= limit) Triple(bytes, url, type) else null
}

/** The manifest and its server are verified by the add-on; another server only if public (verified once per session). */
private fun allowed(
    session: LiveDashSessions.Session,
    url: String,
): Boolean {
    val uri = runCatching { URI(url) }.getOrNull()
    val host = uri?.host
    return when {
        host == null || uri.scheme !in setOf("http", "https") -> false
        sameOrigin(uri, URI(session.manifest)) || host in session.publicHosts -> true
        else -> PublicAddress.isPublicUrl(url).also { if (it) session.publicHosts.add(host) }
    }
}

/** DASH through the server: no FFmpeg, the connection limit counts streams and the provider's DASH sessions. */
internal suspend fun io.ktor.server.application.ApplicationCall.playDash(
    live: LiveTvContext,
    owner: String,
    source: cz.klucon.lumaframe.server.extensions.live.LiveSource,
    provider: String,
    place: Pair<StationView, Int>,
) {
    live.streams.leaveAll(owner)
    val used = live.streams.active().count { it.provider == provider } + live.dash.active(provider, except = owner)
    val limit = source.maxConnections
    if (limit != null && used >= limit) {
        respondProblem(
            HttpStatusCode.ServiceUnavailable,
            "live-busy",
            "All connections to the provider are in use. Stop watching another channel.",
            "stream-limit",
        )
    } else {
        val session = live.dash.open(owner, provider, source.url, source.userAgent)
        val (station, index) = place
        val language = station.sources[index].audioLanguage
        session.unconfirmed.set(station.sources[index].id)
        respond(
            LivePlayResponse(
                session.id,
                dashManifestPath(session.id),
                index,
                station.sources.size,
                "dash",
                language,
                station.languages,
                station.sourceOptions(),
            ),
        )
    }
}

/** The same scheme, server and port (default port by scheme). */
internal fun sameOrigin(
    a: URI,
    b: URI,
): Boolean = a.scheme == b.scheme && a.host == b.host && effectivePort(a) == effectivePort(b)

private fun effectivePort(uri: URI) =
    if (uri.port != -1) {
        uri.port
    } else if (uri.scheme == "https") {
        HTTPS_PORT
    } else {
        HTTP_PORT
    }

private const val HTTPS_PORT = 443
private const val HTTP_PORT = 80
