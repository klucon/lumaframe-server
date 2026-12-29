/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId

/** Where and how an uploaded photo from a phone is stored. */
internal object PhoneBackupFiles {
    val EXTENSIONS = setOf("jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "dng", "mp4", "mov", "3gp", "mkv", "webm")
    private const val MAX_NAME = 120
    private const val MAX_TRIES = 1_000
    private const val HEX = 16

    /** A file name without a path and odd characters, with a known extension; null = not a photo or a video. */
    fun safeName(name: String?): String? {
        val base =
            name
                ?.substringAfterLast('/')
                ?.substringAfterLast('\\')
                ?.trim()
                .orEmpty()
        val ext = base.substringAfterLast('.', "").lowercase()
        if (ext !in EXTENSIONS) return null
        val stem =
            base
                .substringBeforeLast('.')
                .replace(Regex("[^\\p{L}\\p{N} ._()-]"), "_")
                .trim('.', ' ')
                .take(MAX_NAME)
        return "${stem.ifEmpty { "photo" }}.$ext"
    }

    /** The folder of a user's backup: `<root>/<user>/<year>/<month>` by the capture date ([takenMs], else now). */
    fun folder(
        root: Path,
        username: String,
        takenMs: Long?,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Path {
        val date = Instant.ofEpochMilli(takenMs ?: System.currentTimeMillis()).atZone(zone)
        val user = username.replace(Regex("[^\\p{L}\\p{N}._-]"), "_").trim('.').ifEmpty { "user" }
        return root.resolve(user).resolve("%04d".format(date.year)).resolve("%02d".format(date.monthValue))
    }

    /**
     * Writes [input] into [folder] as [name] (with a number when the name is taken) and checks the SHA-256 [expected];
     * returns the stored path and size, or null when the content does not match (nothing is left behind).
     */
    fun store(
        input: InputStream,
        folder: Path,
        name: String,
        expected: String,
        maxBytes: Long,
    ): Pair<Path, Long>? {
        Files.createDirectories(folder)
        val part = Files.createTempFile(folder, ".upload-", ".part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val size = Files.newOutputStream(part).use { copy(input, it, digest, maxBytes) }
            val matches = size >= 0 && digest.digest().joinToString("") { "%02x".format(it) } == expected
            return if (matches) free(folder, name).let { Files.move(part, it, StandardCopyOption.ATOMIC_MOVE) to size } else null
        } finally {
            Files.deleteIfExists(part)
        }
    }

    /** Copies at most [maxBytes] and feeds [digest]; returns the size, or -1 when the input is larger. */
    private fun copy(
        input: InputStream,
        out: java.io.OutputStream,
        digest: MessageDigest,
        maxBytes: Long,
    ): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE * HEX)
        var size = 0L
        var n = input.read(buffer)
        while (n >= 0 && size + n <= maxBytes) {
            size += n
            digest.update(buffer, 0, n)
            out.write(buffer, 0, n)
            n = input.read(buffer)
        }
        return if (n >= 0) -1 else size
    }

    private fun free(
        folder: Path,
        name: String,
    ): Path {
        val stem = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.')
        return (0 until MAX_TRIES)
            .asSequence()
            .map { folder.resolve(if (it == 0) name else "$stem ($it).$ext") }
            .first { !Files.exists(it) }
    }
}
