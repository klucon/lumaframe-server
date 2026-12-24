/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library.segments

import cz.klucon.lumaframe.server.storage.MediaSegment
import cz.klucon.lumaframe.server.storage.SegmentFile
import cz.klucon.lumaframe.server.storage.SegmentStore
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Audio fingerprint of part of a file: (path, start in s, length in s) → Chromaprint points; empty = cannot be read. */
fun interface AudioFingerprint {
    fun read(
        path: String,
        start: Double,
        length: Double,
    ): IntArray
}

/** Fingerprints through FFmpeg (the chromaprint muxer). */
class FfmpegFingerprint(
    private val ffmpeg: String,
) : AudioFingerprint {
    override fun read(
        path: String,
        start: Double,
        length: Double,
    ): IntArray {
        val process =
            ProcessBuilder(command(path, start, length))
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        val killer = Thread { if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly() }
        killer.isDaemon = true
        killer.start()
        val bytes = process.inputStream.use { it.readAllBytes() }
        process.waitFor()
        val ints = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asIntBuffer()
        return IntArray(ints.remaining()).also(ints::get)
    }

    private fun command(
        path: String,
        start: Double,
        length: Double,
    ) = listOf(ffmpeg, "-v", "error", "-nostdin", "-threads", "1", "-ss", "%.3f".format(java.util.Locale.ROOT, start)) +
        listOf("-t", "%.3f".format(java.util.Locale.ROOT, length), "-i", path, "-map", "0:a:0", "-ac", "2") +
        listOf("-f", "chromaprint", "-fp_format", "raw", "-")

    private companion object {
        const val TIMEOUT_SECONDS = 120L
    }
}

/**
 * Detecting the opening intro and the end credits: each episode is compared with the nearest episodes of the same season and
 * the span is stored when the episodes agree on it. Works only with new and changed episodes; the run is time-limited.
 */
class SegmentScanner(
    private val store: SegmentStore,
    private val fingerprints: AudioFingerprint,
    private val limit: Duration = Duration.ofHours(MAX_HOURS),
) {
    private val log = LoggerFactory.getLogger(SegmentScanner::class.java)

    /** Walks seasons with uncompared episodes; returns the number of processed episodes and found spans. */
    fun scanAll(progress: (Int, Int) -> Unit = { _, _ -> }): Pair<Int, Int> {
        val until = Instant.now().plus(limit)
        val seasons = store.pendingSeasons()
        var files = 0
        var found = 0
        for ((index, season) in seasons.withIndex()) {
            if (Instant.now().isAfter(until) || Thread.currentThread().isInterrupted) break
            progress(index, seasons.size)
            val results = scan(season)
            files += results.size
            found += results.sum()
        }
        return files to found
    }

    /** Compares the uncompared episodes of one season; returns the number of found spans for each. */
    fun scan(seasonId: Long): List<Int> {
        val all = store.season(seasonId)
        val prints = HashMap<Long, Pair<IntArray, IntArray>>()

        fun prints(f: SegmentFile) = prints.getOrPut(f.id) { intro(f) to credits(f) }
        return all.withIndex().filter { it.value.pending }.map { (index, file) ->
            val others = neighbours(all, index)
            val segments =
                runCatching { compare(file, prints(file), others.map(::prints)) }.getOrElse { e ->
                    log.warn("Could not detect segments of file {}: {}", file.id, e.toString())
                    emptyList()
                }
            store.saveScan(file, others.size, segments)
            segments.size
        }
    }

    private fun compare(
        file: SegmentFile,
        own: Pair<IntArray, IntArray>,
        others: List<Pair<IntArray, IntArray>>,
    ): List<MediaSegment> {
        val intro = AudioMatch.agreed(others.mapNotNull { AudioMatch.common(own.first, it.first) }, others.size)
        val credits = AudioMatch.agreed(others.mapNotNull { AudioMatch.common(own.second, it.second) }, others.size)
        val offset = creditsStart(file)
        return listOfNotNull(
            intro?.let { segment("intro", it, 0.0, file) },
            credits?.let { segment("credits", it, offset, file) },
        )
    }

    private fun segment(
        kind: String,
        span: Span,
        offset: Double,
        file: SegmentFile,
    ): MediaSegment? {
        val start = ((span.start + offset) * MILLIS).toLong()
        val end = ((span.end + offset) * MILLIS).toLong().coerceAtMost(file.durationMs)
        return if (end > start) MediaSegment(kind, start, end) else null
    }

    private fun intro(f: SegmentFile) = fingerprints.read(f.path, 0.0, minOf(INTRO_SECONDS, f.durationMs / MILLIS * INTRO_SHARE))

    private fun credits(f: SegmentFile) = fingerprints.read(f.path, creditsStart(f), CREDITS_SECONDS)

    /** Credits are searched for in the last minutes; in short episodes only in the last third (not mistaken for the intro). */
    private fun creditsStart(f: SegmentFile): Double {
        val seconds = f.durationMs / MILLIS
        return maxOf(seconds - CREDITS_SECONDS, seconds * (1 - INTRO_SHARE))
    }

    companion object {
        private const val MAX_HOURS = 3L
        private const val MILLIS = 1000.0
        private const val INTRO_SECONDS = 600.0
        private const val INTRO_SHARE = 0.33
        private const val CREDITS_SECONDS = 240.0

        /** The nearest episodes of the season (alternately previous and next), other items than [index] (not its other versions). */
        internal fun neighbours(
            files: List<SegmentFile>,
            index: Int,
        ): List<SegmentFile> =
            files.indices
                .filter { files[it].itemId != files[index].itemId }
                .sortedBy { kotlin.math.abs(it - index) }
                .take(SegmentStore.NEIGHBOURS)
                .map { files[it] }
    }
}
