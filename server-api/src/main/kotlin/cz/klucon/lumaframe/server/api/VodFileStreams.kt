/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.extensions.external.AddonEndpoint
import cz.klucon.lumaframe.server.extensions.live.PublicAddress
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * A file from the provider played through the server (Xtream Codes video on demand): the file address contains
 * the subscription credentials and is often HTTP only, so the client never gets it. The client gets
 * a random ticket `/api/v1/vod/stream/{ticket}` and the server passes the file on, including seeking (HTTP Range).
 */
class VodFileStreams(
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMillis: Long = TTL_MILLIS,
) {
    internal class Ticket(
        val url: String,
        /** Confirmed addresses of the add-on server (`host:port`); redirects may go only to them or to a public address. */
        val endpoints: List<String>,
        @Volatile var expires: Long,
    )

    private val tickets = ConcurrentHashMap<String, Ticket>()
    private val random = SecureRandom()

    /** A ticket for a file at a confirmed add-on address; null = the address is not allowed. */
    fun open(
        url: String,
        endpoints: List<String>,
    ): String? {
        if (!onEndpoint(url, endpoints)) return null
        val now = clock()
        tickets.entries.removeIf { it.value.expires < now }
        if (tickets.size >= MAX_TICKETS) tickets.entries.minByOrNull { it.value.expires }?.let { tickets.remove(it.key) }
        val id = ByteArray(ID_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        tickets[id] = Ticket(url, endpoints, now + ttlMillis)
        return id
    }

    /** A valid ticket; every use extends it (a long movie with pauses). */
    internal fun get(id: String): Ticket? = tickets[id]?.takeIf { it.expires >= clock() }?.also { it.expires = clock() + ttlMillis }

    internal companion object {
        const val TTL_MILLIS = 6 * 60 * 60_000L
        const val MAX_TICKETS = 500
        const val ID_BYTES = 24

        fun onEndpoint(
            url: String,
            endpoints: List<String>,
        ): Boolean = url.length <= MAX_URL && AddonEndpoint.of(url.substringBefore('?')).let { it != null && it in endpoints }

        /** The next redirect step: again to a confirmed address, or to a public server (the provider's CDN), not into the local network. */
        fun allowedHop(
            url: String,
            endpoints: List<String>,
        ): Boolean = onEndpoint(url, endpoints) || (url.length <= MAX_URL && PublicAddress.isPublicUrl(url))

        private const val MAX_URL = 4_000
    }
}

private val CLIENT: HttpClient =
    HttpClient
        .newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(CONNECT_SECONDS))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

private const val CONNECT_SECONDS = 10L
private const val MAX_REDIRECTS = 5
private const val BUFFER = 64 * 1024
private val CONTAINER = Regex("^[a-z0-9]{1,5}$")
private val PASSED_HEADERS = listOf(HttpHeaders.ContentRange, HttpHeaders.AcceptRanges)

/** The add-on response `{url, protocol: "file", container}` → a ticket for the client; null = an address outside the confirmed server. */
internal fun fileStreamPlayback(
    streams: VodFileStreams,
    value: JsonObject,
    endpoints: List<String>,
): JsonObject? {
    val ticket = value.vodText("url")?.let { streams.open(it, endpoints) }
    val container = value.vodText("container")?.lowercase()?.takeIf { CONTAINER.matches(it) }
    return ticket?.let {
        JsonObject(
            buildMap {
                put("url", JsonPrimitive("/api/v1/vod/stream/$it"))
                put("protocol", JsonPrimitive("file"))
                container?.let { c -> put("container", JsonPrimitive(c)) }
            },
        )
    }
}

/** Opens the file at the provider (with redirects only to allowed addresses); null = a disallowed address or a connection error. */
internal fun openUpstream(
    ticket: VodFileStreams.Ticket,
    range: String?,
    url: String = ticket.url,
    hops: Int = 0,
): HttpResponse<InputStream>? {
    val response = url.takeIf { hops <= MAX_REDIRECTS && VodFileStreams.allowedHop(it, ticket.endpoints) }?.let { fetch(it, range) }
    val location = response?.headers()?.firstValue(HttpHeaders.Location)?.orElse(null)
    if (response == null || response.statusCode() !in REDIRECTS || location == null) return response
    response.body().close()
    return runCatching { URI(url).resolve(location).toString() }.getOrNull()?.let { openUpstream(ticket, range, it, hops + 1) }
}

/** One request without redirects; the exception text may contain an address with credentials – do not pass it on. */
private fun fetch(
    url: String,
    range: String?,
): HttpResponse<InputStream>? {
    val request =
        HttpRequest
            .newBuilder(URI(url))
            .GET()
            .header("User-Agent", "Lumaframe")
            .apply { range?.let { header(HttpHeaders.Range, it) } }
            .build()
    return runCatching { CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream()) }.getOrNull()
}

private val REDIRECTS = setOf(301, 302, 303, 307, 308)

/** The type by extension when the provider sends a generic `application/octet-stream` (the browser then does not play the video). */
private val MEDIA_TYPES =
    mapOf(
        "mp4" to ContentType("video", "mp4"),
        "m4v" to ContentType("video", "mp4"),
        "mkv" to ContentType("video", "x-matroska"),
        "webm" to ContentType("video", "webm"),
        "ts" to ContentType("video", "mp2t"),
        "avi" to ContentType("video", "x-msvideo"),
        "mov" to ContentType("video", "quicktime"),
    )

/** Passing the file to the client (Range, length, type); the ticket is the only authorization (players do not send the session). */
internal fun Route.vodFileStreamRoute(streams: VodFileStreams) {
    get("/api/v1/vod/stream/{ticket}") {
        val ticket =
            call.parameters["ticket"]?.let(streams::get)
                ?: return@get call.respondProblem(
                    HttpStatusCode.NotFound,
                    "not-found",
                    "Playback expired, play the title again",
                    "stream",
                )
        val upstream = withContext(Dispatchers.IO) { openUpstream(ticket, call.request.headers[HttpHeaders.Range]) }
        val status = upstream?.statusCode()
        if (upstream == null || status !in setOf(HttpStatusCode.OK.value, HttpStatusCode.PartialContent.value)) {
            withContext(Dispatchers.IO) { upstream?.body()?.close() }
            return@get call.respondProblem(
                HttpStatusCode.BadGateway,
                "addon-response",
                "The provider did not hand out the file",
                "stream-unavailable",
            )
        }
        call.respond(UpstreamContent(upstream, ticket.url))
    }
}

private class UpstreamContent(
    private val upstream: HttpResponse<InputStream>,
    url: String,
) : OutgoingContent.WriteChannelContent() {
    override val status = HttpStatusCode.fromValue(upstream.statusCode())
    override val contentLength: Long? =
        upstream
            .headers()
            .firstValue(HttpHeaders.ContentLength)
            .orElse(null)
            ?.toLongOrNull()
    override val contentType: ContentType =
        upstream
            .headers()
            .firstValue(HttpHeaders.ContentType)
            .orElse(null)
            ?.let { runCatching { ContentType.parse(it) }.getOrNull() }
            ?.takeIf { it.contentType == "video" || it.contentType == "audio" }
            ?: MEDIA_TYPES[url.substringBefore('?').substringAfterLast('.').lowercase()]
            ?: ContentType.Application.OctetStream
    override val headers =
        io.ktor.http.Headers.build {
            for (name in PASSED_HEADERS) {
                upstream
                    .headers()
                    .firstValue(name)
                    .orElse(null)
                    ?.let { append(name, it) }
            }
            append(HttpHeaders.CacheControl, "no-store")
        }

    override suspend fun writeTo(channel: ByteWriteChannel) {
        withContext(Dispatchers.IO) {
            upstream.body().use { input ->
                val buffer = ByteArray(BUFFER)
                try {
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        channel.writeFully(buffer, 0, n)
                    }
                } catch (_: IOException) {
                    // The client seeked or closed the player – the connection to the provider closes.
                }
            }
        }
    }
}
