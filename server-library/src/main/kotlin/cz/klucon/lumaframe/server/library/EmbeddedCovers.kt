/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Covers embedded in audio files (MP3 APIC, M4A/M4B covr, FLAC picture) and covers in EPUB. For an album or title
 * without an image in the folder the scan stores a reference `embedded:<file>`; the cover is extracted with ffmpeg only on first
 * display into `/cache/covers` (the originals stay untouched). A file without a cover is remembered by a `.none` marker,
 * so ffmpeg is not run again until the file changes.
 */
class EmbeddedCovers(
    cacheDir: Path,
    private val ffmpeg: String?,
) {
    private val dir: Path = cacheDir.resolve("covers")
    private val gate = Semaphore(PARALLEL)

    /** Path to an image from the index: a regular file, or an extracted embedded cover; null = no cover. */
    fun resolve(stored: String): Path? = if (stored.startsWith(PREFIX)) extract(Path.of(stored.removePrefix(PREFIX))) else Path.of(stored)

    private fun extract(source: Path): Path? {
        if ((ffmpeg == null && !isArchive(source)) || !Files.isRegularFile(source)) return null
        val key = sha256("$source|${Files.getLastModifiedTime(source).toMillis()}")
        val out = dir.resolve("$key.jpg")
        val none = dir.resolve("$key.none")
        return when {
            Files.exists(out) -> out
            Files.exists(none) -> null
            else -> {
                gate.acquire()
                try {
                    create(source, key, out, none)
                } finally {
                    gate.release()
                }
            }
        }
    }

    private fun create(
        source: Path,
        key: String,
        out: Path,
        none: Path,
    ): Path? {
        if (Files.exists(out)) return out
        Files.createDirectories(dir)
        val tmp = dir.resolve("$key.${Thread.currentThread().threadId()}.tmp.jpg")
        val ok = (if (isArchive(source)) archive(source, tmp) else run(source, tmp)) && Files.exists(tmp) && Files.size(tmp) > 0
        if (ok) {
            Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } else {
            Files.deleteIfExists(tmp)
            runCatching { Files.createFile(none) }
        }
        return out.takeIf { ok }
    }

    /** Cover of an EPUB e-book or the first page of a CBZ comic directly from the archive – without ffmpeg. */
    private fun archive(
        source: Path,
        target: Path,
    ): Boolean {
        val bytes = if (isEpub(source)) Opf.coverBytes(source) else BookReader.cbzPage(source, 0)?.bytes
        return bytes?.let { Files.write(target, it) } != null
    }

    private fun isEpub(source: Path) = MediaNames.extension(source.fileName.toString()) == "epub"

    private fun isArchive(source: Path) = MediaNames.extension(source.fileName.toString()) in setOf("epub", "cbz")

    private fun run(
        source: Path,
        target: Path,
    ): Boolean {
        val p =
            ProcessBuilder(
                ffmpeg,
                "-v",
                "error",
                "-nostdin",
                "-y",
                "-i",
                source.toString(),
                "-map",
                "0:v:0",
                "-an",
                "-frames:v",
                "1",
                "-c:v",
                "mjpeg",
                "-q:v",
                "3",
                "-f",
                "image2",
                target.toString(),
            ).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
        if (!p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            return false
        }
        return p.exitValue() == 0
    }

    private fun sha256(text: String) =
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    companion object {
        const val PREFIX = "embedded:"
        private const val PARALLEL = 2
        private const val TIMEOUT_SECONDS = 20L

        /** Reference to the embedded cover of an audio file (stored by the scan). */
        fun of(file: Path): String = PREFIX + file
    }
}
