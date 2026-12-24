/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

/** What the client (browser, TV, mobile) can play directly. Codecs and containers in lower case as in ffprobe. */
data class ClientCapabilities(
    val containers: Set<String>,
    val videoCodecs: Set<String>,
    val audioCodecs: Set<String>,
    /** The largest picture width worth sending (for example 1920 for Full HD). */
    val maxWidth: Int? = null,
    /** Can the screen do HDR (HDR10/HLG)? Without HDR, transcoding with tone mapping is needed. */
    val hdr: Boolean = false,
    val dolbyVision: Boolean = false,
    /** Preferred audio languages (ISO 639-1/2), for example en, eng. */
    val languages: List<String> = emptyList(),
)

enum class PlaybackMode { DIRECT, REMUX, TRANSCODE, UNKNOWN }

/** Decision about playing a file, with reasons and the selected audio track. */
data class Decision(
    val mode: PlaybackMode,
    /** Machine-readable reasons: container, video-codec, audio-codec, resolution, hdr, not-analyzed … */
    val reasons: List<String>,
    /** Index of the audio track in the file (order among audio tracks); null = default. */
    val audioTrack: Int? = null,
)

/** Technical data of the file needed for the decision (from ffprobe). */
data class FileTech(
    val container: String?,
    val videoCodec: String?,
    val width: Int?,
    val hdr: String,
    val audio: List<Pair<String?, String?>>,
)

/**
 * Playback mode decision. Order: direct → remux (codecs fit, the container does not) → transcode.
 * Audio: the first track in a preferred language the client supports; if there is none, the audio is transcoded.
 */
object PlaybackDecider {
    /** Container from ffprobe (for example "mov" for MP4, "matroska" for both MKV and WebM) → names as the client reports them. */
    private val CONTAINER_ALIASES =
        mapOf(
            "mov" to setOf("mp4", "m4v", "mov"),
            "matroska" to setOf("mkv", "matroska", "webm"),
            "mpegts" to setOf("ts", "mpegts"),
            "avi" to setOf("avi"),
            "ogg" to setOf("ogg"),
        )

    fun decide(
        file: FileTech?,
        client: ClientCapabilities,
    ): Decision {
        if (file?.videoCodec == null) return Decision(PlaybackMode.UNKNOWN, listOf("not-analyzed"))
        val audio = pickAudio(file, client)
        val reasons = mutableListOf<String>()
        val containerOk =
            CONTAINER_ALIASES[file.container]
                .orEmpty()
                .ifEmpty {
                    setOfNotNull(
                        file.container,
                    )
                }.any { it in client.containers }
        if (file.videoCodec !in client.videoCodecs) reasons += "video-codec"
        if (client.maxWidth != null && (file.width ?: 0) > client.maxWidth) reasons += "resolution"
        if (needsToneMapping(file.hdr, client)) reasons += "hdr"
        if (audio == null && file.audio.isNotEmpty()) reasons += "audio-codec"
        val mode =
            when {
                reasons.isNotEmpty() -> PlaybackMode.TRANSCODE
                !containerOk -> PlaybackMode.REMUX.also { reasons += "container" }
                else -> PlaybackMode.DIRECT
            }
        return Decision(mode, reasons, audio)
    }

    private fun needsToneMapping(
        hdr: String,
        client: ClientCapabilities,
    ): Boolean =
        when {
            hdr == "SDR" -> false
            hdr.startsWith("Dolby Vision") && !hdr.contains('+') -> !client.dolbyVision // pure DV without a compatibility layer
            else -> !client.hdr
        }

    /** Audio track: preferred language and a supported codec, otherwise the first supported one; null = none supported. */
    private fun pickAudio(
        file: FileTech,
        client: ClientCapabilities,
    ): Int? {
        val supported = file.audio.withIndex().filter { (_, a) -> a.first in client.audioCodecs }
        val preferred =
            client.languages.firstNotNullOfOrNull { lang ->
                supported.firstOrNull { (_, a) -> a.second != null && Languages.normalize(a.second!!) == Languages.normalize(lang) }
            }
        return (preferred ?: supported.firstOrNull())?.index
    }
}
