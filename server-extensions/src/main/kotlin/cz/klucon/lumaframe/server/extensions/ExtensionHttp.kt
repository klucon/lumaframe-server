/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** An HTTP response for an add-on. */
class HttpResult(
    val status: Int,
    val body: ByteArray,
    val contentType: String?,
    val location: String? = null,
) {
    val text: String get() = body.toString(Charsets.UTF_8)
}

/** The add-on wanted a domain that is not in its manifest. */
class DomainNotAllowedException(
    host: String,
) : IOException("Domain '$host' is not in the add-on manifest")

/**
 * The add-on's HTTP client: only HTTPS to declared domains (and their subdomains), a time limit, a limited response
 * size and the server's User-Agent (what an add-on does not declare, it does not get).
 */
class ExtensionHttp(
    private val domains: List<String>,
    private val userAgent: String,
    private val timeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS),
    private val client: HttpClient = shared,
) {
    fun allowed(uri: URI): Boolean {
        val host = uri.host?.lowercase() ?: return false
        return uri.scheme == "https" && domains.any { host == it || host.endsWith(".$it") }
    }

    /** GET; follows redirects (at most 5) only to allowed domains. */
    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult {
        var uri = URI.create(url)
        repeat(MAX_REDIRECTS) {
            val result = once(uri, headers)
            val location = result.location?.takeIf { result.status in REDIRECTS } ?: return result
            uri = uri.resolve(location)
        }
        throw IOException("Too many redirects")
    }

    /** POST with a JSON body (sign-in, download request); redirects are not followed. */
    fun post(
        url: String,
        json: String,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult = once(URI.create(url), headers + ("Content-Type" to "application/json"), json)

    private fun once(
        uri: URI,
        headers: Map<String, String>,
        json: String? = null,
    ): HttpResult {
        if (!allowed(uri)) throw DomainNotAllowedException(uri.host ?: uri.toString())
        val request =
            HttpRequest
                .newBuilder(uri)
                .timeout(timeout)
                .header("User-Agent", userAgent)
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .apply { if (json == null) GET() else POST(HttpRequest.BodyPublishers.ofString(json)) }
                .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        val body = response.body().use { it.readNBytes(MAX_BYTES + 1) }
        if (body.size > MAX_BYTES) throw IOException("The response is larger than ${MAX_BYTES / MIB} MB")
        val h = response.headers()
        return HttpResult(response.statusCode(), body, h.firstValue("Content-Type").orElse(null), h.firstValue("Location").orElse(null))
    }

    private companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 30L
        const val MIB = 1024 * 1024
        const val MAX_BYTES = 20 * MIB
        const val MAX_REDIRECTS = 5
        val REDIRECTS = setOf(301, 302, 303, 307, 308)

        // The caller checks that redirects stay within the allowed domains; the client does not follow them itself.
        val shared: HttpClient =
            HttpClient
                .newBuilder()
                .connectTimeout(Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()
    }
}
