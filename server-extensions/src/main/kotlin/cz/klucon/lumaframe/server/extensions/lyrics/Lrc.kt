/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.lyrics

/** A lyrics line with its start time in ms. */
data class LyricsLine(
    val timeMs: Long,
    val text: String,
)

/**
 * The LRC format: lines `[mm:ss.xx]text` (also several times per line), the `[offset:±ms]` tag shifts all times,
 * other tags (`[ar:…]`, `[ti:…]`) and words with times inside a line (`<mm:ss.xx>`) are skipped.
 */
object Lrc {
    private val TIME = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val OFFSET = Regex("""^\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)
    private const val MS_DIGITS = 3
    private const val SECONDS_PER_MINUTE = 60
    private const val MS_PER_SECOND = 1000
    private val WORD_TIME = Regex("""<\d{1,3}:\d{1,2}(?:[.:]\d{1,3})?>""")

    /** Does the text have line times? */
    fun isSynced(text: String): Boolean = text.lineSequence().any { TIME.find(it.trim())?.range?.first == 0 }

    fun parse(text: String): List<LyricsLine> {
        val offset =
            text
                .lineSequence()
                .firstNotNullOfOrNull {
                    OFFSET
                        .find(it.trim())
                        ?.groupValues
                        ?.get(1)
                        ?.toLongOrNull()
                } ?: 0L
        return text
            .lineSequence()
            .map(String::trim)
            .flatMap { line ->
                val times = generateSequence(TIME.matchAt(line, 0)) { m -> TIME.matchAt(line, m.range.last + 1) }.toList()
                val rest =
                    line
                        .substring(
                            times
                                .lastOrNull()
                                ?.range
                                ?.last
                                ?.plus(1) ?: 0,
                        ).replace(WORD_TIME, "")
                        .trim()
                times.map { LyricsLine(maxOf(0L, millis(it) - offset), rest) }
            }.sortedBy { it.timeMs }
            .toList()
    }

    /** Plain text from LRC (without times and tags). */
    fun plain(text: String): String = if (isSynced(text)) parse(text).joinToString("\n") { it.text } else text.trim()

    private fun millis(m: MatchResult): Long {
        val (min, sec, frac) = m.destructured
        val fraction = frac.padEnd(MS_DIGITS, '0').take(MS_DIGITS).toLongOrNull() ?: 0L
        return (min.toLong() * SECONDS_PER_MINUTE + sec.toLong()) * MS_PER_SECOND + fraction
    }
}
