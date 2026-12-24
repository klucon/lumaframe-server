/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

/** An input track of a live stream; [index] = order among tracks of the same kind (`0:a:N`, `0:s:N`). */
data class LiveTrack(
    val index: Int,
    val language: String?,
    val title: String?,
    val codec: String,
    /** Audio: audio description (disposition `visual impaired`); subtitles: for the deaf (`hearing impaired`). */
    val accessibility: Boolean = false,
    val default: Boolean = false,
    /** Channel layout according to FFmpeg (`stereo`, `5.1(side)`); audio only. */
    val channels: String? = null,
)

/** The original picture of the live stream, before any transcoding. */
data class LiveVideo(
    val codec: String,
    val width: Int,
    val height: Int,
    val fps: Double?,
)

/** Audio tracks and subtitles of the input; subtitles text-only (convertible to WebVTT). */
data class LiveTracks(
    val audio: List<LiveTrack>,
    val subtitles: List<LiveTrack>,
    val video: LiveVideo? = null,
) {
    /**
     * The input header from the FFmpeg output (`Input #0 … Stream #0:1[0x101](ces): Audio: aac …`). For HLS the tracks
     * repeat under every program – each index is counted once. End of the header: `Stream mapping:` / `Output #0`.
     */
    class Parser {
        private val audio = linkedMapOf<Int, LiveTrack>()
        private val subtitles = linkedMapOf<Int, LiveTrack>()
        private var last: Pair<Boolean, Int>? = null
        private var input = false
        private var video: LiveVideo? = null

        /** The next output line; true = the input header ended and [result] is ready. */
        fun accept(line: String): Boolean {
            when {
                line.startsWith("Input #0") -> input = true
                !input -> Unit
                line.startsWith("Stream mapping:") || line.startsWith("Output #") -> return true
                VIDEO.containsMatchIn(line) -> video(line)
                else -> STREAM.find(line)?.let(::stream) ?: TITLE.find(line)?.let { title(it.groupValues[1].trim()) }
            }
            return false
        }

        /** Order by stream number (as FFmpeg counts `0:a:N`); subtitles text-only, but with the original order. */
        fun result() =
            LiveTracks(
                ordered(audio),
                ordered(subtitles).filter { it.codec in TEXT_SUBTITLES },
                video,
            )

        /** The first picture of the input; others (other HLS qualities, images) are not used, `0:v:0` is played. */
        private fun video(line: String) {
            last = null
            val size = SIZE.find(line)
            if (video != null || size == null) return
            video =
                LiveVideo(
                    VIDEO.find(line)!!.groupValues[1],
                    size.groupValues[1].toInt(),
                    size.groupValues[2].toInt(),
                    FPS
                        .find(line)
                        ?.groupValues
                        ?.get(1)
                        ?.toDoubleOrNull(),
                )
        }

        private fun ordered(tracks: Map<Int, LiveTrack>) = tracks.toSortedMap().values.mapIndexed { i, t -> t.copy(index = i) }

        private fun stream(match: MatchResult) {
            val id = match.groupValues[1]
            val language = match.groupValues[2]
            val kind = match.groupValues[3]
            val codec = match.groupValues[4]
            val rest = match.value
            val isAudio = kind == "Audio"
            val target = if (isAudio) audio else subtitles
            val streamId = id.toInt()
            last = null
            if (target.containsKey(streamId)) return
            target[streamId] =
                LiveTrack(
                    index = 0,
                    language = language.ifEmpty { null }?.takeIf { it != "und" },
                    title = null,
                    codec = codec,
                    accessibility = if (isAudio) "(visual impaired)" in rest else "(hearing impaired)" in rest,
                    default = "(default)" in rest,
                    channels = if (isAudio) CHANNELS.find(rest)?.groupValues?.get(1) else null,
                )
            last = isAudio to streamId
        }

        private fun title(value: String) {
            val (isAudio, id) = last ?: return
            val target = if (isAudio) audio else subtitles
            target[id]?.let { target[id] = it.copy(title = value.take(MAX_TITLE).ifEmpty { null }) }
        }
    }

    companion object {
        /** Separator of the track choice in the stream key (`addon:channel#a1s0`). */
        const val SEPARATOR = "#"

        fun keySuffix(
            audio: Int,
            subtitle: Int?,
        ): String = if (audio == 0 && subtitle == null) "" else SEPARATOR + "a$audio" + (subtitle?.let { "s$it" } ?: "")

        private val STREAM = Regex("""^\s+Stream #0:(\d+)(?:\[0x[0-9a-fA-F]+])?(?:\(([a-z]{2,3})\))?: (Audio|Subtitle): (\w+).*$""")
        private val VIDEO = Regex("""^\s+Stream #0:\d+\S*: Video: (\w+)""")
        private val SIZE = Regex(""", (\d{2,5})x(\d{2,5})\b""")
        private val FPS = Regex(""", ([\d.]+) fps""")
        private val CHANNELS = Regex("""\d+ Hz, ([^,]+)""")
        private val TITLE = Regex("""^\s+title\s+: (.*)$""")
        private const val MAX_TITLE = 80
        val TEXT_SUBTITLES = setOf("dvb_teletext", "subrip", "webvtt", "mov_text", "ass", "ssa", "text")
    }
}
