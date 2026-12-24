/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import cz.klucon.lumaframe.server.platform.ProcessOutput
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Subtitles embedded in the video as WebVTT for the browser. FFmpeg extracts them once (reading the whole file)
 * and the result is stored in /cache/subtitles; image subtitles (PGS, VobSub) cannot be converted.
 */
class EmbeddedSubtitles(
    private val ffmpeg: String,
    cacheDir: Path,
) {
    private val dir: Path = cacheDir.resolve("subtitles")

    // A fixed set of locks by target hash – a map of locks would grow with every file forever.
    private val locks = Array(LOCK_STRIPES) { Any() }

    /** WebVTT of subtitle track [index] (order among subtitle tracks); null = cannot be converted. */
    fun vtt(
        fileId: Long,
        source: Path,
        index: Int,
        codec: String?,
    ): Path? {
        val modified = runCatching { Files.getLastModifiedTime(source).toMillis() }.getOrNull()
        if (codec !in TEXT_CODECS || index < 0 || modified == null) return null
        val target = dir.resolve("$fileId-$index-$modified.vtt")
        return synchronized(locks[Math.floorMod(target.toString().hashCode(), LOCK_STRIPES)]) {
            if (Files.exists(target)) target else extract(source, index, target)
        }
    }

    private fun extract(
        source: Path,
        index: Int,
        target: Path,
    ): Path? {
        Files.createDirectories(dir)
        val partial = dir.resolve(target.fileName.toString() + ".part")
        val ok =
            runCatching {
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
                        "0:s:$index",
                        "-f",
                        "webvtt",
                        partial.toString(),
                    ).redirectErrorStream(true).start()
                ProcessOutput.read(p, TIMEOUT_SECONDS).ok
            }.getOrDefault(false)
        return if (ok && Files.size(partial) > 0) {
            Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            target
        } else {
            Files.deleteIfExists(partial)
            null
        }
    }

    companion object {
        /** Text subtitle codecs that can be converted to WebVTT. */
        val TEXT_CODECS = setOf("subrip", "srt", "ass", "ssa", "mov_text", "webvtt", "text")
        private const val TIMEOUT_SECONDS = 300L
        private const val LOCK_STRIPES = 64
    }
}
