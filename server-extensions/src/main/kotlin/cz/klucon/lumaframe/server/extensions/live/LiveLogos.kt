/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration

/**
 * Channel logos: providers often have them on HTTP (a page on HTTPS would block them), so the server
 * downloads them, caches them and serves them itself. Only public addresses, only images, at most [MAX_BYTES].
 */
class LiveLogos(
    cacheDir: Path,
) {
    private val root = cacheDir.resolve("live-logos")
    private val client =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    /** The logo file and its type; null when the logo cannot be obtained. */
    fun logo(url: String): Pair<Path, String>? {
        val key = HexDigits.of(MessageDigest.getInstance("SHA-256").digest(url.toByteArray())).take(KEY_LENGTH)
        Files.createDirectories(root)
        // A direct lookup of known extensions instead of walking the whole directory on every request.
        val cached = TYPES.keys.map { root.resolve("$key.$it") }.firstOrNull { Files.isRegularFile(it) }
        return cached?.let { it to type(it) } ?: fetch(url, key)
    }

    private fun fetch(
        url: String,
        key: String,
    ): Pair<Path, String>? {
        val uri =
            runCatching { URI(url) }.getOrNull()?.takeIf {
                it.scheme in setOf("http", "https") &&
                    it.host != null &&
                    it.userInfo == null
            }
        val public =
            uri?.let { u -> runCatching { InetAddress.getAllByName(u.host).all(PublicAddress::isPublic) }.getOrDefault(false) } == true
        val response =
            if (!public) {
                null
            } else {
                runCatching {
                    client.send(
                        HttpRequest
                            .newBuilder(uri)
                            .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                            .header("User-Agent", "Lumaframe")
                            .build(),
                        HttpResponse.BodyHandlers.ofInputStream(),
                    )
                }.getOrNull()
            }
        val ext =
            response
                ?.headers()
                ?.firstValue("Content-Type")
                ?.orElse(null)
                ?.let(::extension)
        if (response == null || response.statusCode() != HTTP_OK || ext == null) {
            response?.body()?.close()
            return null
        }
        val bytes = response.body().use { it.readNBytes(MAX_BYTES + 1) }
        return if (bytes.size > MAX_BYTES) null else root.resolve("$key.$ext").also { writeAtomic(it, bytes) }.let { it to type(it) }
    }

    /** Writes through a temporary file: a concurrent request never gets a half-written logo. */
    private fun writeAtomic(
        target: Path,
        bytes: ByteArray,
    ) {
        val temp = Files.createTempFile(root, ".logo-", ".part")
        try {
            Files.write(temp, bytes)
            Files.move(temp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun type(file: Path): String = TYPES.entries.first { file.fileName.toString().endsWith(".${it.key}") }.value

    private fun extension(contentType: String): String? = TYPES.entries.firstOrNull { contentType.lowercase().startsWith(it.value) }?.key

    private object HexDigits {
        fun of(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val MAX_BYTES = 512 * 1024
        const val TIMEOUT_SECONDS = 6L
        const val HTTP_OK = 200
        const val KEY_LENGTH = 32

        // Deliberately no SVG (scripts); raster formats only.
        val TYPES = mapOf("png" to "image/png", "jpg" to "image/jpeg", "webp" to "image/webp", "gif" to "image/gif")
    }
}
