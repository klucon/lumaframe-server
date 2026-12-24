/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.external

import java.net.URI

/**
 * The provider's server address from the add-on settings (protocol 2, setting type `url`), for example an IPTV server.
 * By saving the settings the administrator confirms it: the runner then allows the add-on exactly this host and port, even over HTTP.
 */
object AddonEndpoint {
    private val HOST = Regex("^(?:[a-z0-9-]+(?:\\.[a-z0-9-]+)+|[0-9]{1,3}(?:\\.[0-9]{1,3}){3})$")
    private const val HTTP_PORT = 80
    private const val HTTPS_PORT = 443
    private const val MAX_PORT = 65_535
    const val MAX_LINES = 10

    /** `host:port` of the address, or null when the value is not an acceptable server address. */
    fun of(value: String): String? {
        val uri = runCatching { URI(value.trim()) }.getOrNull()
        val host = uri?.host?.lowercase()
        val valid =
            uri != null &&
                uri.scheme in setOf("http", "https") &&
                host != null &&
                HOST.matches(host) &&
                uri.userInfo == null &&
                uri.fragment == null
        val port =
            when {
                uri == null -> -1
                uri.port != -1 -> uri.port
                uri.scheme == "https" -> HTTPS_PORT
                else -> HTTP_PORT
            }
        return if (valid && port in 1..MAX_PORT) "$host:$port" else null
    }

    /**
     * Addresses on separate lines (type `urls`): `host:port` of each address, or null when any line is not acceptable
     * or there are too many. A line with a file on the server ([isFile]) gives no network permission.
     */
    fun all(value: String): List<String>? {
        val lines = lines(value)
        val endpoints = lines.filterNot(::isFile).map { of(it) ?: return null }
        return endpoints.takeIf { lines.size in 1..MAX_LINES }
    }

    private val FILE = Regex("^/[^\\u0000\\r\\n]{1,1000}\\.(?:m3u8?|xml|gz)$", RegexOption.IGNORE_CASE)

    /** A file on the server instead of an address (M3U playlist, XMLTV guide): an absolute path without `.` and `..`. */
    fun isFile(line: String): Boolean = FILE.matches(line) && line.split('/').drop(1).none { it.isEmpty() || it == "." || it == ".." }

    private const val OFF = "#off "

    /**
     * Enabled lines of a `urls` value; null = none. A disabled line has the prefix `#off `, stays in the settings,
     * but the add-on does not get it and has no network permission for its address.
     */
    fun active(value: String): String? = lines(value).filterNot { it.startsWith(OFF) }.joinToString("\n").ifEmpty { null }

    /** All lines including disabled ones, without the disabled marker (check on save). */
    fun unmarked(value: String): String = lines(value).joinToString("\n") { it.removePrefix(OFF).trim() }

    /** Non-empty lines of a `urls` value. */
    fun lines(value: String): List<String> = value.lines().map { it.trim() }.filter { it.isNotEmpty() }
}
