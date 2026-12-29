/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import org.slf4j.LoggerFactory
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/**
 * Takes finished live stream segments into the recording file. A recording is thus just another viewer: with viewers of the same
 * channel it shares one provider connection. A segment is read once, even if it stays in the list longer.
 */
class SegmentCollector(
    private val stream: LiveStream,
) {
    private var last = -1

    /** Appends new segments to [out]; returns how many there were. */
    fun collect(out: OutputStream): Int {
        val names = runCatching { Files.readAllLines(stream.dir.resolve(LiveCommands.PLAYLIST)) }.getOrDefault(emptyList())
        var count = 0
        val segments = names.mapNotNull { name -> SEGMENT.matchEntire(name)?.let { it.groupValues[1].toInt() to name } }
        // A recording starts from the short window, even when the stream keeps older segments for time shift.
        if (last < 0) last = (segments.lastOrNull()?.first ?: 0) - LiveCommands.WINDOW
        for ((number, name) in segments.filter { it.first > last }) {
            // The segment may have dropped out of the window meanwhile; the recording continues with the next one.
            runCatching { Files.copy(stream.dir.resolve(name), out) }.onSuccess { count++ }
            last = number
        }
        return count
    }

    private companion object {
        val SEGMENT = Regex("live(\\d+)\\.ts")
    }
}

/** Finishing a recording: joining the parts into one MKV without changing video and audio, duration and preview. */
class RecordingFiles(
    private val ffmpeg: String,
    private val ffprobe: String?,
) {
    private val log = LoggerFactory.getLogger(RecordingFiles::class.java)

    /** Joins [parts] into [target]; the file in progress is created in the work folder [work] on the same disk. */
    fun join(
        parts: List<Path>,
        work: Path,
        target: Path,
    ): Boolean {
        val list = work.resolve("parts.txt")
        Files.write(list, parts.map { "file '${it.fileName}'" })
        val temp = work.resolve("joined.mkv")
        val command =
            listOf(ffmpeg, "-hide_banner", "-nostdin", "-loglevel", "error", "-y", "-fflags", "+genpts", "-f", "concat", "-safe", "0") +
                listOf("-i", list.toString(), "-map", "0:v:0?", "-map", "0:a?", "-c", "copy", temp.toString())
        // Joining needs space for a full copy; on a full disk it does not start and the parts stay.
        val needed = parts.sumOf { runCatching { Files.size(it) }.getOrDefault(0L) }
        val room = runCatching { Files.getFileStore(work).usableSpace }.getOrDefault(Long.MAX_VALUE)
        val ok = room > needed && run(command, JOIN_MINUTES) != null && Files.exists(temp) && Files.size(temp) > 0
        if (ok) {
            Files.createDirectories(target.parent)
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE)
        } else {
            if (room <= needed) log.warn("Cannot join the recording: not enough disk space")
            Files.deleteIfExists(temp)
        }
        return ok
    }

    /** File duration in seconds; null = cannot be determined. */
    fun seconds(file: Path): Double? =
        ffprobe
            ?.let { run(listOf(it, "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", file.toString()), PROBE_MINUTES) }
            ?.trim()
            ?.toDoubleOrNull()

    /** A preview from the start of the programme; when it fails, the library shows a tile without an image. */
    fun thumbnail(
        file: Path,
        target: Path,
        atSeconds: Long,
    ) {
        run(
            listOf(ffmpeg, "-hide_banner", "-nostdin", "-loglevel", "error", "-y", "-ss", "$atSeconds", "-i", file.toString()) +
                listOf("-frames:v", "1", "-vf", "thumbnail,scale=640:-2", "-q:v", "4", target.toString()),
            PROBE_MINUTES,
        )
    }

    /** Command output, or null on error. */
    private fun run(
        command: List<String>,
        minutes: Long,
    ): String? {
        val output = Files.createTempFile("lumaframe-recording", ".log")
        return try {
            val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start()
            val ended = process.waitFor(minutes, TimeUnit.MINUTES)
            if (!ended) process.destroyForcibly()
            val text = Files.readString(output)
            if (ended && process.exitValue() == 0) {
                text
            } else {
                log.warn("Processing the recording failed: {}", text.lines().lastOrNull { it.isNotBlank() }?.take(MAX_LOG) ?: "timeout")
                null
            }
        } finally {
            Files.deleteIfExists(output)
        }
    }

    companion object {
        private const val JOIN_MINUTES = 60L
        private const val PROBE_MINUTES = 2L
        private const val MAX_LOG = 300
        private const val MAX_NAME_BYTES = 120
        private val FORBIDDEN = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+")

        /** Programme title as a file or folder name (without forbidden characters, shortened to a reasonable length). */
        fun safeName(title: String): String {
            var name = title.replace(FORBIDDEN, " ").replace(Regex("\\s+"), " ").trim(' ', '.')
            while (name.toByteArray().size > MAX_NAME_BYTES) name = name.dropLast(1).trimEnd(' ', '.')
            return name.ifEmpty { "_" }
        }
    }
}
