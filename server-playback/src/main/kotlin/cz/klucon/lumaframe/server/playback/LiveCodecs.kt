/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import cz.klucon.lumaframe.server.platform.ProcessOutput
import java.nio.file.Files
import java.nio.file.Path

/**
 * Live stream codecs for the HLS master playlist. From `CODECS` the player knows right away that it cannot play the picture
 * (typically HEVC in a browser without hardware decoding) and asks for transcoding – without waiting for unplayable segments.
 */
class LiveCodecs(
    /** The ffprobe program; null = codecs are not detected (master playlist without `CODECS`). */
    private val ffprobe: String?,
) {
    /** HLS master playlist with a single variant [LiveCommands.PLAYLIST]; [playlist] = the already prepared segment list. */
    fun master(
        stream: LiveStream,
        playlist: String,
    ): String {
        val codecs =
            stream.codecs ?: playlist
                .lineSequence()
                .firstOrNull { LiveCommands.SEGMENT.matches(it) }
                ?.let { probe(stream.dir.resolve(it)) }
                ?.also { stream.codecs = it }
        return masterPlaylist(
            codecs,
            stream.subtitle?.let { i ->
                stream.tracks?.subtitles?.firstOrNull { it.index == i }
                    ?: LiveTrack(i, null, null, "webvtt")
            },
        )
    }

    private fun probe(segment: Path): String? {
        val program = ffprobe?.takeIf { Files.isRegularFile(segment) } ?: return null
        return runCatching {
            val p =
                ProcessBuilder(
                    program,
                    "-v",
                    "error",
                    "-show_entries",
                    "stream=codec_type,codec_name,profile,level",
                    "-of",
                    "compact=p=0",
                    segment.toString(),
                ).redirectErrorStream(true).start()
            fromProbe(ProcessOutput.read(p, PROBE_SECONDS).text())
        }.getOrNull()
    }

    companion object {
        private const val PROBE_SECONDS = 5L

        /** For live TV FFmpeg always transcodes audio to AAC-LC. */
        private const val AAC = "mp4a.40.2"

        /** H.264 profiles (name from ffprobe) → profile_idc and constraint flags. */
        private val AVC_PROFILES =
            mapOf(
                "constrained baseline" to "42E0",
                "baseline" to "4200",
                "main" to "4D40",
                "extended" to "5800",
                "high" to "6400",
                "high 10" to "6E00",
                "high 4:2:2" to "7A00",
                "high 4:4:4 predictive" to "F400",
            )

        /** The master playlist; with [subtitle] also WebVTT subtitles as a SUBTITLES group, enabled right away. */
        fun masterPlaylist(
            codecs: String?,
            subtitle: LiveTrack? = null,
        ): String =
            buildString {
                append("#EXTM3U\n#EXT-X-VERSION:3\n")
                if (subtitle != null) {
                    val name = (subtitle.title ?: subtitle.language ?: "Subtitles").replace(Regex("[\"\\n\\r]"), "")
                    append("#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"").append(name).append('"')
                    subtitle.language?.let { append(",LANGUAGE=\"").append(it).append('"') }
                    append(",DEFAULT=YES,AUTOSELECT=YES,FORCED=NO,URI=\"").append(LiveCommands.SUBTITLE_PLAYLIST).append("\"\n")
                }
                append("#EXT-X-STREAM-INF:BANDWIDTH=$BANDWIDTH")
                if (codecs != null) append(",CODECS=\"").append(codecs).append('"')
                if (subtitle != null) append(",SUBTITLES=\"subs\"")
                append('\n').append(LiveCommands.PLAYLIST).append('\n')
            }

        /** Output of `ffprobe -of compact=p=0` (a line per stream) → `CODECS` per RFC 6381; null = unknown picture. */
        fun fromProbe(output: String): String? {
            val streams =
                output.lines().filter { it.isNotBlank() }.map { line ->
                    line.split('|').associate {
                        it.substringBefore('=') to
                            it.substringAfter('=')
                    }
                }
            val video = streams.firstOrNull { it["codec_type"] == "video" }
            val videoCodec = video?.let { videoCodec(it["codec_name"], it["profile"], it["level"]?.toIntOrNull()) } ?: return null
            return if (streams.any { it["codec_type"] == "audio" }) "$videoCodec,$AAC" else videoCodec
        }

        /** Video codec in the `CODECS` form (avc1.PPCCLL, hvc1.P.C.Lnn.B0); null = another codec. */
        fun videoCodec(
            name: String?,
            profile: String?,
            level: Int?,
        ): String? {
            val p = profile.orEmpty().lowercase()
            return when (name) {
                "h264" -> "avc1." + (AVC_PROFILES[p] ?: "6400") + "%02X".format(level?.takeIf { it in LEVELS } ?: AVC_LEVEL)
                "hevc" -> if (p.contains("10")) "hvc1.2.4.L${hevcLevel(level)}.B0" else "hvc1.1.6.L${hevcLevel(level)}.B0"
                else -> null
            }
        }

        private fun hevcLevel(level: Int?) = level?.takeIf { it in LEVELS } ?: HEVC_LEVEL

        private val LEVELS = 1..255
        private const val AVC_LEVEL = 40
        private const val HEVC_LEVEL = 120
        private const val BANDWIDTH = 8_000_000
    }
}
