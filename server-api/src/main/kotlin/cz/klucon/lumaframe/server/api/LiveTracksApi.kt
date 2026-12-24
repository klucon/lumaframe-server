/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.playback.LiveTrack
import cz.klucon.lumaframe.server.playback.LiveVideo
import io.ktor.http.ContentType
import kotlinx.serialization.Serializable

/** A live stream track; [index] = the order for `?audio=` / `?subtitle=` when playing. */
@Serializable
data class LiveTrackResponse(
    val index: Int,
    val language: String?,
    val title: String?,
    val codec: String,
    /** Audio = audio description, subtitles = for the hard of hearing. */
    val accessibility: Boolean,
    val default: Boolean,
    /** The audio channel layout (`stereo`, `5.1(side)`). */
    val channels: String? = null,
)

/** The channel's original video before any transcoding. */
@Serializable
data class LiveVideoResponse(
    val codec: String,
    val width: Int,
    val height: Int,
    val fps: Double?,
)

@Serializable
data class LiveTracksResponse(
    /** false = FFmpeg has not read the input yet, ask again. */
    val ready: Boolean,
    val audio: List<LiveTrackResponse>,
    val subtitles: List<LiveTrackResponse>,
    val audioIndex: Int,
    val subtitleIndex: Int?,
    val video: LiveVideoResponse? = null,
)

/** The live stream file type: a video segment, a WebVTT subtitle segment or a subtitle playlist. */
internal fun segmentType(name: String) =
    when {
        name.endsWith(".vtt") -> ContentType("text", "vtt")
        name.endsWith(".m3u8") -> ContentType("application", "vnd.apple.mpegurl")
        else -> ContentType("video", "mp2t")
    }

internal fun LiveTrack.toResponse() = LiveTrackResponse(index, language, title, codec, accessibility, default, channels)

internal fun LiveVideo.toResponse() = LiveVideoResponse(codec, width, height, fps)
