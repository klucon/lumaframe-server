/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path

/**
 * Converting external subtitles to WebVTT for the web player. Browsers support only WebVTT;
 * SRT and ASS/SSA (without styles) are converted, VTT passes unchanged. Encoding: UTF-8, otherwise Windows-1250
 * (older Czech subtitles); the BOM is removed.
 */
object Subtitles {
    private const val MAX_BYTES = 10 * 1024 * 1024
    private val SRT_TIME = Regex("(\\d{1,2}:\\d{2}:\\d{2}),(\\d{3})")
    private val ASS_TAG = Regex("\\{[^}]*}")
    private val ASS_TIME = Regex("^(\\d+):(\\d{2}):(\\d{2})[.,](\\d{2})$")

    /** Formats we can convert. */
    val CONVERTIBLE = setOf("srt", "vtt", "ass", "ssa")

    fun toVtt(path: Path): String? {
        val format = MediaNames.extension(path.fileName.toString())
        if (format !in CONVERTIBLE || Files.size(path) > MAX_BYTES) return null
        val text = decode(Files.readAllBytes(path)).replace("\r\n", "\n").replace('\r', '\n')
        return when (format) {
            "vtt" -> text
            "srt" -> srt(text)
            else -> ass(text)
        }
    }

    fun decode(bytes: ByteArray): String {
        val utf8 =
            runCatching {
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            }.getOrElse { if (it is CharacterCodingException) null else throw it }
        return (utf8 ?: String(bytes, Charset.forName("windows-1250"))).removePrefix("\uFEFF")
    }

    /** SRT: times with a comma → with a dot, WEBVTT header; block numbering may stay (in VTT it is the cue id). */
    fun srt(text: String): String = "WEBVTT\n\n" + SRT_TIME.replace(text.trim()) { "${it.groupValues[1]}.${it.groupValues[2]}" } + "\n"

    /** ASS/SSA: Dialogue lines from the [Events] section – start, end and text without style tags. */
    fun ass(text: String): String {
        var format: List<String> = emptyList()
        val cues = mutableListOf<String>()
        var inEvents = false
        for (line in text.lines()) {
            val trimmed = line.trim()
            when {
                trimmed.startsWith("[") -> inEvents = trimmed.equals("[Events]", ignoreCase = true)
                inEvents && trimmed.startsWith("Format:", ignoreCase = true) ->
                    format = trimmed.substringAfter(':').split(',').map { it.trim().lowercase() }
                inEvents && trimmed.startsWith("Dialogue:", ignoreCase = true) && format.isNotEmpty() ->
                    cue(trimmed.substringAfter(':').trim(), format)?.let { cues += it }
            }
        }
        return "WEBVTT\n\n" + cues.joinToString("\n\n") + "\n"
    }

    private fun cue(
        body: String,
        format: List<String>,
    ): String? {
        val parts = body.split(',', limit = format.size)
        val start = assTime(parts.getOrNull(format.indexOf("start")))
        val end = assTime(parts.getOrNull(format.indexOf("end")))
        val text =
            parts
                .getOrNull(format.indexOf("text"))
                ?.let {
                    ASS_TAG
                        .replace(it, "")
                        .replace("\\N", "\n")
                        .replace("\\n", "\n")
                        .replace("\\h", " ")
                        .trim()
                }
        return if (start == null || end == null || text.isNullOrEmpty()) null else "$start --> $end\n$text"
    }

    private fun assTime(value: String?): String? {
        val m = value?.trim()?.let { ASS_TIME.find(it) } ?: return null
        val g = m.groupValues
        return "%02d:%s:%s.%s0".format(g[1].toInt(), g[2], g[3], g[4])
    }
}
