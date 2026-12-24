/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * HLS variant choice: FFmpeg takes the first variant from a master playlist, so for providers with an adaptive
 * stream the lowest quality. In `/v1/stream` the add-on can ask for the highest (`variant: highest`) –
 * the server then downloads the master playlist and passes FFmpeg the variant with the highest bitrate up to [MAX_HEIGHT] lines.
 */
object HlsVariants {
    private const val MAX_HEIGHT = 1080
    private const val MAX_BYTES = 256 * 1024
    private const val HTTP_OK = 200
    private const val TIMEOUT_SECONDS = 8L
    private const val MAX_REDIRECTS = 5
    private val REDIRECTS = setOf(301, 302, 303, 307, 308)
    private val client =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            // Redirects one at a time with a target check – automatic ones could lead to an internal address (SSRF).
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()
    private val ATTRIBUTE = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")

    /** Address of the best variant from the master playlist; null = the playlist has no variant. */
    fun highest(
        playlist: String,
        base: URI,
    ): String? {
        val lines = playlist.lineSequence().map { it.trim() }.toList()
        val variants =
            lines.mapIndexedNotNull { i, line ->
                if (!line.startsWith("#EXT-X-STREAM-INF:")) return@mapIndexedNotNull null
                val uri = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return@mapIndexedNotNull null
                val attributes = ATTRIBUTE.findAll(line.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2] }
                val height = attributes["RESOLUTION"]?.substringAfter('x')?.toIntOrNull()
                val bandwidth = attributes["BANDWIDTH"]?.toLongOrNull() ?: 0L
                Triple(uri, height, bandwidth)
            }
        val fitting = variants.filter { (it.second ?: 0) <= MAX_HEIGHT }.ifEmpty { variants }
        val best = fitting.maxByOrNull { it.third } ?: return null
        return runCatching { base.resolve(best.first).toString() }.getOrNull()
    }

    /** The best variant of the stream [url], otherwise [url] unchanged (error, a single variant, a non-public address). */
    fun resolve(
        url: String,
        userAgent: String?,
    ): String = runCatching { fetchHighest(url, userAgent) }.getOrNull() ?: url

    private fun fetchHighest(
        url: String,
        userAgent: String?,
    ): String? {
        val origin = URI.create(url)
        var current: URI? = origin
        var hops = 0
        var result: String? = null
        while (current != null && hops <= MAX_REDIRECTS) {
            val request =
                HttpRequest
                    .newBuilder(current)
                    .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                    .header("User-Agent", userAgent ?: "Lumaframe")
                    .build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
            val from: URI = current
            if (response.statusCode() in REDIRECTS) {
                response.body().close()
                current =
                    response
                        .headers()
                        .firstValue("Location")
                        .orElse(null)
                        ?.let { runCatching { from.resolve(it) }.getOrNull() }
                        ?.takeIf { allowed(it.toString(), origin) }
                hops++
            } else {
                val text = response.body().use { it.readNBytes(MAX_BYTES).toString(Charsets.UTF_8) }
                result = highest(text, from)?.takeIf { response.statusCode() == HTTP_OK && allowed(it, origin) }
                current = null
            }
        }
        return result
    }

    /**
     * A further address (redirect, variant) may lead only to the same origin as the given stream (scheme, host, port),
     * or to a public address – not into the server's internal network.
     */
    internal fun allowed(
        url: String,
        origin: URI,
    ): Boolean {
        val u = runCatching { URI(url) }.getOrNull()?.takeIf { it.scheme == "http" || it.scheme == "https" }
        val sameOrigin = u != null && u.scheme == origin.scheme && u.host == origin.host && u.port == origin.port
        return u != null && (sameOrigin || PublicAddress.isPublicUrl(url))
    }
}
