/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Timeline previews: one frame per [STEP_SECONDS] s, created only when the player asks for it. The whole
 * library is therefore not processed in advance. Frames are in /cache/previews; files unused for long are deleted after startup.
 */
class FramePreviews(
    private val ffmpeg: String,
    cacheDir: Path,
) {
    private val root: Path = cacheDir.resolve("previews")
    private val slots = Semaphore(MAX_PARALLEL)

    /** The frame (JPEG) nearest to the time [atMs]; null = cannot be created or the server is busy with other previews. */
    fun frame(
        fileId: Long,
        source: Path,
        atMs: Long,
    ): Path? {
        val modified = runCatching { Files.getLastModifiedTime(source).toMillis() }.getOrNull() ?: return null
        val second = (atMs.coerceAtLeast(0) / MILLIS / STEP_SECONDS) * STEP_SECONDS
        val target = root.resolve("$fileId-$modified").resolve("$second.jpg")
        return when {
            Files.exists(target) -> target
            !slots.tryAcquire(WAIT_SECONDS, TimeUnit.SECONDS) -> null
            else ->
                try {
                    extract(source, second, target)
                } finally {
                    slots.release()
                }
        }
    }

    private fun extract(
        source: Path,
        second: Long,
        target: Path,
    ): Path? {
        Files.createDirectories(target.parent)
        val partial = Files.createTempFile(target.parent, "frame", ".part")
        return try {
            val process = ProcessBuilder(command(ffmpeg, source, second, partial)).redirectErrorStream(true).start()
            process.outputStream.close()
            val done = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!done) process.destroyForcibly()
            if (done && process.exitValue() == 0 && Files.size(partial) > 0) {
                Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } else {
                null
            }
        } finally {
            Files.deleteIfExists(partial)
        }
    }

    /** Deletes previews of files nobody has looked at for [age]. */
    fun cleanUp(age: Duration = KEEP) {
        if (!Files.isDirectory(root)) return
        val limit = Instant.now().minus(age)
        Files.list(root).use { dirs ->
            dirs.filter { Files.getLastModifiedTime(it).toInstant().isBefore(limit) }.forEach { it.toFile().deleteRecursively() }
        }
    }

    companion object {
        const val STEP_SECONDS = 10L
        private const val MILLIS = 1000L
        private const val MAX_PARALLEL = 2
        private const val WAIT_SECONDS = 4L
        private const val TIMEOUT_SECONDS = 10L
        private val KEEP = Duration.ofDays(30)

        /** The nearest keyframe (without computing the exact time) scaled to a width of 240. */
        internal fun command(
            ffmpeg: String,
            source: Path,
            second: Long,
            target: Path,
        ) = listOf(
            ffmpeg,
            "-v",
            "quiet",
            "-nostdin",
            "-y",
            "-threads",
            "1",
            "-noaccurate_seek",
            "-ss",
            "$second",
            "-i",
            source.toString(),
        ) +
            listOf("-map", "0:v:0", "-an", "-sn", "-frames:v", "1", "-vf", "scale=240:-2,format=yuvj420p", "-q:v", "5", "-f", "mjpeg") +
            target.toString()
    }
}
