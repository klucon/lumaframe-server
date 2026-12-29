/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Result of a live TV source check. */
data class ProbeResult(
    /** ok = streams smoothly, stall = initial data and then nothing, dead = does not stream. */
    val status: String,
    val codec: String? = null,
    val width: Int? = null,
    val height: Int? = null,
)

/**
 * Live TV source check: FFmpeg reads the stream for [SECONDS] seconds without transcoding and reports progress (`-progress`).
 * The provider first sends a burst from its buffer (tens of seconds) and then data in chunks (~10 s every
 * ~10 s), HLS in whole segments (~6 s). A smooth source therefore adds at least half of the elapsed time from [BASE_MS] to the end
 * (minus one late segment); a stalled one adds nothing.
 */
object LiveProbe {
    const val SECONDS = 25L
    private const val BASE_MS = 4_000L
    private const val MIN_WINDOW_MS = 15_000L
    private const val US_PER_MS = 1_000L
    private const val MIN_RATE = 2 // at least 1/2 of real time
    private const val SEGMENT_SLACK_MS = 6_000L
    private const val POLL_MS = 250L
    private const val MS = 1_000L
    private const val STOP_SECONDS = 2L
    private const val JOIN_MS = 1_000L
    private const val MAX_STDERR = 64 * 1024
    private val OUT_TIME = Regex("^out_time_us=(\\d+)$")
    private val VIDEO = Regex("""Stream #\d+:\d+[^:]*: Video: (\w+)[^\n]*?, (\d{2,5})x(\d{2,5})""")

    fun command(
        ffmpeg: String,
        url: String,
        userAgent: String? = null,
    ): List<String> =
        listOf(
            ffmpeg,
            "-hide_banner",
            "-nostdin",
            "-nostats",
            "-rw_timeout",
            "8000000",
        ) + LiveCommands.userAgent(userAgent) +
            listOf(
                "-i",
                url,
                "-map",
                "0:v:0?",
                "-map",
                "0:a:0?",
                "-c",
                "copy",
                "-progress",
                "pipe:1",
                "-stats_period",
                "0.5",
                "-f",
                "null",
                "-",
            )

    /**
     * Starts the check; [abort] = interrupt (for example watching started on the same provider) – then null.
     * The URL contains credentials, so it is never printed anywhere.
     */
    fun run(
        ffmpeg: String,
        url: String,
        userAgent: String? = null,
        abort: () -> Boolean,
    ): ProbeResult? {
        val process = ProcessBuilder(command(ffmpeg, url, userAgent)).start()
        val samples = java.util.concurrent.ConcurrentLinkedQueue<Pair<Long, Long>>()
        val started = System.currentTimeMillis()
        val stderr = StringBuilder()
        val out =
            thread(isDaemon = true, name = "lumaframe-live-probe") {
                runCatching {
                    process.inputStream.bufferedReader().forEachLine { line ->
                        OUT_TIME.find(line.trim())?.let { samples += (System.currentTimeMillis() - started) to it.groupValues[1].toLong() }
                    }
                }
            }
        val err =
            thread(isDaemon = true, name = "lumaframe-live-probe-err") {
                runCatching {
                    process.errorStream.bufferedReader().forEachLine { if (stderr.length < MAX_STDERR) stderr.appendLine(it) }
                }
            }
        var aborted = false
        while (process.isAlive && System.currentTimeMillis() - started < SECONDS * MS) {
            if (abort()) {
                aborted = true
                break
            }
            Thread.sleep(POLL_MS)
        }
        process.destroy()
        if (!process.waitFor(STOP_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly()
        out.join(JOIN_MS)
        err.join(JOIN_MS)
        if (aborted) return null
        val video = VIDEO.find(stderr)?.groupValues
        val end = System.currentTimeMillis() - started
        return ProbeResult(evaluate(samples.toList(), end), video?.get(1), video?.get(2)?.toIntOrNull(), video?.get(3)?.toIntOrNull())
    }

    /** State from the progress [samples] (time since start in ms → stream time read in µs) over [durationMs]. */
    fun evaluate(
        samples: List<Pair<Long, Long>>,
        durationMs: Long,
    ): String {
        val read = samples.filter { it.second > 0 }
        if (read.isEmpty()) return "dead"
        val base = read.lastOrNull { it.first <= BASE_MS } ?: read.first()
        val last = read.last()
        // Samples arrive even without new data (progress is reported regularly) – the window is measured to the end of the check.
        val window = maxOf(last.first, durationMs - 1) - base.first
        val advanced = (last.second - base.second) / US_PER_MS
        // HLS adds whole segments (~6 s), so one segment arriving late must not turn a smooth source into a stalled one.
        return if (window >= MIN_WINDOW_MS && advanced * MIN_RATE + SEGMENT_SLACK_MS >= window) "ok" else "stall"
    }
}
