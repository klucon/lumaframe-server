/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import cz.klucon.lumaframe.server.platform.ProcessOutput
import cz.klucon.lumaframe.server.storage.FileToProbe
import cz.klucon.lumaframe.server.storage.ProbeStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Technical file analysis through ffprobe (MEDIA-PIPELINE): container, duration, video (codec, resolution,
 * bit depth, HDR10 / HLG / Dolby Vision), audio and subtitle tracks, chapters. The output is stored as
 * compact JSON and serves the web (detail page) and the playback decision.
 */
object MediaProbe {
    private val json = Json { ignoreUnknownKeys = true }

    /** Converts the output of `ffprobe -print_format json -show_format -show_streams -show_chapters` to compact JSON. */
    fun summarize(ffprobeJson: String): String {
        val root = json.parseToJsonElement(ffprobeJson).jsonObject
        val streams = (root["streams"] as? JsonArray ?: JsonArray(emptyList())).map { it.jsonObject }
        val format = root["format"]?.jsonObject
        val video = streams.firstOrNull { it.str("codec_type") == "video" && it.obj("disposition")?.int("attached_pic") != 1 }
        return buildJsonObject {
            put("container", format?.str("format_name")?.substringBefore(','))
            put("durationMs", format?.str("duration")?.toDoubleOrNull()?.let { (it * MILLIS).toLong() })
            put("bitrate", format?.str("bit_rate")?.toLongOrNull())
            put("video", video?.let(::video) ?: JsonPrimitive(null as String?))
            put("audio", buildJsonArray { streams.filter { it.str("codec_type") == "audio" }.forEach { add(audio(it)) } })
            put("subtitles", buildJsonArray { streams.filter { it.str("codec_type") == "subtitle" }.forEach { add(subtitle(it)) } })
            put("chapters", root["chapters"]?.jsonArray?.size ?: 0)
            // Audio files (spoken word, music): tags for title, author, narrator, order.
            if (video == null) put("tags", tags(format?.obj("tags")))
        }.toString()
    }

    private fun tags(t: JsonObject?): JsonObject =
        buildJsonObject {
            for (key in TAGS) {
                val value =
                    t
                        ?.entries
                        ?.firstOrNull { it.key.equals(key, ignoreCase = true) }
                        ?.let { (it.value as? JsonPrimitive)?.contentOrNull?.trim()?.take(MAX_TAG) }
                if (!value.isNullOrEmpty()) put(key, value)
            }
        }

    private fun video(s: JsonObject): JsonObject =
        buildJsonObject {
            put("codec", s.str("codec_name"))
            put("profile", s.str("profile"))
            put("width", s.int("width"))
            put("height", s.int("height"))
            put("bitDepth", bitDepth(s))
            put("frameRate", frameRate(s.str("avg_frame_rate") ?: s.str("r_frame_rate")))
            put("hdr", hdr(s))
        }

    private fun audio(s: JsonObject): JsonObject =
        buildJsonObject {
            put("codec", s.str("codec_name"))
            put("profile", s.str("profile"))
            put("channels", s.int("channels"))
            put("language", s.obj("tags")?.str("language")?.takeUnless { it == "und" })
            put("title", s.obj("tags")?.str("title"))
            put("default", s.obj("disposition")?.int("default") == 1)
        }

    private fun subtitle(s: JsonObject): JsonObject =
        buildJsonObject {
            put("codec", s.str("codec_name"))
            put("language", s.obj("tags")?.str("language")?.takeUnless { it == "und" })
            put("title", s.obj("tags")?.str("title"))
            put(
                "forced",
                s.obj("disposition")?.int("forced") == 1 || s.obj("tags")?.str("title")?.contains("forced", ignoreCase = true) == true,
            )
        }

    /** SDR, HDR10, HLG, Dolby Vision (with an HDR10 compatibility layer, if present). */
    internal fun hdr(s: JsonObject): String {
        val dovi =
            (s["side_data_list"] as? JsonArray ?: JsonArray(emptyList())).any {
                it.jsonObject.str("side_data_type")?.contains("DOVI", ignoreCase = true) ==
                    true
            }
        val base =
            when (s.str("color_transfer")) {
                "smpte2084" -> "HDR10"
                "arib-std-b67" -> "HLG"
                else -> "SDR"
            }
        return when {
            dovi && base != "SDR" -> "Dolby Vision + $base"
            dovi -> "Dolby Vision"
            else -> base
        }
    }

    private fun bitDepth(s: JsonObject): Int? =
        s.str("bits_per_raw_sample")?.toIntOrNull()
            ?: s.str("pix_fmt")?.let { fmt ->
                Regex("p(\\d{2})")
                    .find(fmt)
                    ?.groupValues
                    ?.get(1)
                    ?.toIntOrNull()
                    ?: if (fmt.startsWith("yuv")) EIGHT_BIT else null
            }

    private fun frameRate(rate: String?): Double? {
        val (num, den) = rate?.split('/')?.mapNotNull { it.toDoubleOrNull() }?.takeIf { it.size == 2 } ?: return null
        return if (den > 0 && num > 0) Math.round(num / den * HUNDRED) / HUNDRED else null
    }

    private val TAGS = listOf("title", "album", "artist", "album_artist", "composer", "genre", "date", "track", "disc", "comment")
    private const val MAX_TAG = 500

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.obj(key: String) = this[key] as? JsonObject

    private const val MILLIS = 1000.0
    private const val HUNDRED = 100.0
    private const val EIGHT_BIT = 8
}

/**
 * Technical analysis worker: in the background at low priority it takes files without analysis (or changed ones) and runs
 * ffprobe with a time limit. When ffprobe is missing (development without FFmpeg), it logs once and does nothing.
 */
class ProbeService(
    private val store: ProbeStore,
    private val ffprobe: String,
) {
    private val log = LoggerFactory.getLogger(ProbeService::class.java)
    private val wake = Semaphore(0)

    @Volatile private var running = false

    fun start() {
        if (!available()) {
            log.warn("ffprobe ({}) is not available – technical file analysis is disabled", ffprobe)
            return
        }
        running = true
        Thread(::loop, "lumaframe-probe").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    /** Wakes the worker up (for example after a library scan). */
    fun wake() = wake.release()

    fun stop() {
        running = false
        wake.release()
    }

    private fun available(): Boolean =
        runCatching {
            val p = ProcessBuilder(ffprobe, "-version").redirectErrorStream(true).start()
            ProcessOutput.read(p, TIMEOUT_SECONDS).ok
        }.getOrDefault(false)

    private fun loop() {
        while (running) {
            val batch = runCatching { store.pending(BATCH) }.getOrDefault(emptyList())
            if (batch.isEmpty()) {
                wake.tryAcquire(IDLE_SECONDS, TimeUnit.SECONDS)
                continue
            }
            batch.forEach(::probeOne)
        }
    }

    /** Analyses one file and stores the result or the error (for example a damaged file). */
    fun probeOne(file: FileToProbe) {
        val result =
            runCatching {
                val p =
                    ProcessBuilder(
                        ffprobe,
                        "-v",
                        "error",
                        "-print_format",
                        "json",
                        "-show_format",
                        "-show_streams",
                        "-show_chapters",
                        file.path,
                    ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
                val r = ProcessOutput.read(p, TIMEOUT_SECONDS)
                val out = r.text()
                check(r.finished) { "ffprobe did not finish within $TIMEOUT_SECONDS s" }
                check(r.exitCode == 0 && out.isNotBlank()) { "ffprobe could not read the file (damaged or unknown format)" }
                MediaProbe.summarize(out)
            }
        runCatching { store.save(file, result.getOrNull(), result.exceptionOrNull()?.message) }
            .onFailure { log.warn("Could not save the analysis of {}: {}", file.path, it.message) }
    }

    private companion object {
        const val BATCH = 50
        const val IDLE_SECONDS = 30L
        const val TIMEOUT_SECONDS = 60L
    }
}
