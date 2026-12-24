/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import java.nio.file.Files
import java.nio.file.Path

/** Live HLS segment list: trimming to segments from a given sequence number (time shift). */
object LivePlaylist {
    private val SEGMENT = Regex("^(?:live|index)([0-9]{1,9})\\.(?:ts|vtt)$")
    private const val SEQUENCE = "#EXT-X-MEDIA-SEQUENCE:"

    /** Segment sequence number from the file name; null = another line or file. */
    fun number(name: String): Int? =
        SEGMENT
            .matchEntire(name)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()

    /** Segments of the list: sequence number and duration in seconds. */
    fun segments(text: String): List<Pair<Int, Double>> {
        var duration = 0.0
        return text.lines().mapNotNull { line ->
            if (line.startsWith("#EXTINF:")) duration = line.substring(8).substringBefore(',').toDoubleOrNull() ?: 0.0
            number(line)?.let { it to duration }
        }
    }

    /** The list without segments before [first]; the first segment's sequence number shifts so the player continues smoothly. */
    fun from(
        text: String,
        first: Int,
    ): String {
        val lines = text.trimEnd().lines()
        val start = lines.indexOfFirst(::opensSegment)
        if (start < 0) return text
        val kept = StringBuilder()
        val block = StringBuilder()
        var dropped = 0
        for (line in lines.drop(start)) {
            block.append(line).append('\n')
            val number = number(line) ?: continue
            if (number >= first) kept.append(block) else dropped++
            block.clear()
        }
        val header =
            lines.take(start).joinToString("") { line ->
                val sequence = line.takeIf { it.startsWith(SEQUENCE) }?.substringAfter(':')?.toLongOrNull()
                (if (sequence != null) SEQUENCE + (sequence + dropped) else line) + "\n"
            }
        return header + kept + block
    }

    private fun opensSegment(line: String) =
        line.startsWith("#EXTINF") || line.startsWith("#EXT-X-PROGRAM-DATE-TIME") || line == "#EXT-X-DISCONTINUITY"
}

/**
 * Time shift: segments are kept up to [MAX_SECONDS] only for a stream whose viewer asked for it; the others get a short
 * window. All streams together take no more than [maxBytes] and [reserve] always stays free on the disk.
 */
class LiveShift(
    private val maxBytes: Long = MAX_BYTES,
    private val reserve: Long = RESERVE_BYTES,
    private val usable: (Path) -> Long = { runCatching { Files.getFileStore(it).usableSpace }.getOrDefault(0) },
) {
    private class Kept(
        val stream: LiveStream,
        val files: List<Pair<Int, Long>>,
        var from: Int,
    ) {
        var bytes = files.drop(from).sumOf { it.second }

        val shrinkable get() = files.size - from > LiveCommands.WINDOW + SPARE

        fun shrink(): Long = files[from++].second.also { bytes -= it }
    }

    /** Deletes segments nobody needs any more. */
    fun prune(streams: Collection<LiveStream>) {
        val kept = streams.mapNotNull(::plan)
        var total = kept.sumOf { it.bytes }
        val limit = kept.firstOrNull()?.let { minOf(maxBytes, total + usable(it.stream.dir) - reserve) } ?: return
        while (total > limit) {
            total -= kept.filter { it.shrinkable }.maxByOrNull { it.bytes }?.shrink() ?: break
        }
        kept.forEach { k ->
            val first = k.files[k.from].first
            k.stream.firstSegment = first
            // A few extra segments: the player may have asked for them from a list it got a moment ago.
            remove(k.stream.dir, first - SPARE)
        }
    }

    private fun plan(stream: LiveStream): Kept? {
        val files =
            names(stream.dir)
                .filter { it.endsWith(".ts") }
                .mapNotNull { name -> LivePlaylist.number(name)?.let { it to size(stream.dir.resolve(name)) } }
                .sortedBy { it.first }
        if (files.isEmpty()) return null
        val text = runCatching { Files.readString(stream.dir.resolve(LiveCommands.PLAYLIST)) }.getOrDefault("")
        val first = maxOf(stream.firstSegment, if (stream.shifted) oldest(text) else files.last().first - LiveCommands.WINDOW - SPARE)
        return Kept(stream, files, files.indexOfFirst { it.first >= first }.coerceAtLeast(0))
    }

    /** The first segment from which the list does not exceed [MAX_SECONDS]. */
    private fun oldest(text: String): Int {
        var seconds = 0.0
        return LivePlaylist
            .segments(text)
            .asReversed()
            .takeWhile { (_, duration) ->
                seconds += duration
                seconds <= MAX_SECONDS
            }.lastOrNull()
            ?.first ?: 0
    }

    private fun remove(
        dir: Path,
        before: Int,
    ) = names(dir).filter { (LivePlaylist.number(it) ?: before) < before }.forEach { runCatching { Files.deleteIfExists(dir.resolve(it)) } }

    private fun names(dir: Path): List<String> =
        dir
            .toFile()
            .list()
            ?.toList()
            .orEmpty()

    private fun size(file: Path): Long = runCatching { Files.size(file) }.getOrDefault(0)

    companion object {
        const val MAX_SECONDS = 3_600
        private const val GB = 1_000_000_000L
        private const val MAX_BYTES = 10 * GB
        private const val RESERVE_BYTES = 5 * GB
        private const val SPARE = 3
    }
}
