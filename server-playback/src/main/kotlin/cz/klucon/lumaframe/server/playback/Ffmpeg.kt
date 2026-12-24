/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import cz.klucon.lumaframe.server.platform.ProcessOutput
import java.nio.file.Path
import java.util.Locale

/** What to transcode and how. */
data class TranscodeOptions(
    val input: Path,
    /** Total length of the title in ms (for the transcode segment list). */
    val durationMs: Long,
    /** Index of the audio track among the file's audio tracks; null = the first. */
    val audioTrack: Int? = null,
    /** true = the video is only copied (remux), false = transcoded to H.264. */
    val copyVideo: Boolean = false,
    /** The largest output width when transcoding. */
    val maxWidth: Int = DEFAULT_MAX_WIDTH,
    /** HDR → SDR (tone mapping). */
    val toneMap: Boolean = false,
    /** Video codec of the source (from ffprobe) – decides whether the GPU can decode it. */
    val videoCodec: String? = null,
    /** Allow hardware acceleration (turned off after a failed attempt in the session). */
    val hardware: Boolean = true,
    /** Decode on the GPU (turned off when the GPU decoder fails on the file). */
    val hwDecode: Boolean = true,
) {
    companion object {
        const val DEFAULT_MAX_WIDTH = 1920
    }
}

/** Capabilities of the installed FFmpeg detected at startup (jellyfin-ffmpeg has the fast tonemapx filter). */
data class FfmpegFeatures(
    val path: String,
    val tonemapx: Boolean,
    val zscale: Boolean,
    /** GPU node for VAAPI (for example /dev/dri/renderD128) when the test transcode passed; null = CPU only. */
    val vaapiDevice: String? = null,
) {
    companion object {
        /**
         * Detects available filters and hardware acceleration; when FFmpeg is missing, returns null (transcoding is then off).
         * VAAPI is enabled only when a test transcode on the GPU at [renderNodes] actually succeeds.
         */
        fun detect(
            path: String,
            renderNodes: List<String> = emptyList(),
        ): FfmpegFeatures? =
            runCatching {
                val p = ProcessBuilder(path, "-hide_banner", "-filters").redirectErrorStream(true).start()
                val r = ProcessOutput.read(p, TIMEOUT_SECONDS)
                check(r.ok)
                val out = r.text()
                FfmpegFeatures(
                    path,
                    Regex("\\stonemapx\\s").containsMatchIn(out),
                    Regex("\\szscale\\s").containsMatchIn(out),
                    renderNodes.firstOrNull { vaapiWorks(path, it) },
                )
            }.getOrNull()

        private fun vaapiWorks(
            path: String,
            device: String,
        ): Boolean =
            runCatching {
                val p =
                    ProcessBuilder(
                        path,
                        "-v",
                        "error",
                        "-init_hw_device",
                        "vaapi=va:$device",
                        "-f",
                        "lavfi",
                        "-i",
                        "testsrc2=s=320x240:d=0.5",
                        "-vf",
                        "format=nv12,hwupload",
                        "-c:v",
                        "h264_vaapi",
                        "-f",
                        "null",
                        "-",
                    ).redirectErrorStream(true).start()
                ProcessOutput.read(p, TIMEOUT_SECONDS).ok
            }.getOrDefault(false)

        private const val TIMEOUT_SECONDS = 15L
    }
}

/** Building FFmpeg commands and HLS segment lists. */
object HlsCommands {
    const val SEGMENT_SECONDS = 6
    private const val MILLIS = 1000.0

    /** A complete segment list (VOD) over the whole length – the player can seek anywhere, even into the untranscoded part. */
    fun vodPlaylist(durationMs: Long): String {
        val total = durationMs / MILLIS
        val count =
            kotlin.math
                .ceil(total / SEGMENT_SECONDS)
                .toInt()
                .coerceAtLeast(1)
        return buildString {
            append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:$SEGMENT_SECONDS\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-MEDIA-SEQUENCE:0\n")
            for (k in 0 until count) {
                val length = (total - k * SEGMENT_SECONDS).coerceAtMost(SEGMENT_SECONDS.toDouble())
                append("#EXTINF:%.3f,\nseg%d.ts\n".format(Locale.ROOT, length, k))
            }
            append("#EXT-X-ENDLIST\n")
        }
    }

    fun segmentCount(durationMs: Long): Int =
        kotlin.math
            .ceil(durationMs / MILLIS / SEGMENT_SECONDS)
            .toInt()
            .coerceAtLeast(1)

    /**
     * Transcoding from segment [startSegment]: timestamps start at k × 6 s (output_ts_offset) and keyframes
     * are forced every 6 s, so the segments match the list exactly. Output: dir/seg{k}.ts and dir/ffmpeg.m3u8
     * (the list of finished segments, from which the server knows a segment is complete).
     */
    fun transcode(
        ffmpeg: FfmpegFeatures,
        options: TranscodeOptions,
        dir: Path,
        startSegment: Int,
    ): List<String> {
        val start = startSegment * SEGMENT_SECONDS
        val vaapi = ffmpeg.vaapiDevice?.takeIf { options.hardware && !options.copyVideo }
        val hwDecode = vaapi != null && options.hwDecode && options.videoCodec in HW_DECODE
        return listOf(ffmpeg.path, "-hide_banner", "-loglevel", "error", "-nostdin") +
            hwInput(vaapi, hwDecode) +
            (if (start > 0) listOf("-ss", start.toString()) else emptyList()) +
            listOf("-i", options.input.toString(), "-map", "0:v:0", "-map", "0:a:${options.audioTrack ?: 0}?") +
            videoArgs(ffmpeg, options, vaapi, hwDecode) +
            listOf("-c:a", "aac", "-ac", "2", "-b:a", "192k", "-sn") +
            listOf("-output_ts_offset", start.toString(), "-muxdelay", "0") +
            listOf(
                "-f",
                "hls",
                "-hls_time",
                SEGMENT_SECONDS.toString(),
                "-hls_list_size",
                "0",
                "-hls_playlist_type",
                "event",
                // the playlist and the segment are written under a temporary name and renamed when done – a reader never sees half
                "-hls_flags",
                "temp_file",
                "-start_number",
                startSegment.toString(),
                "-hls_segment_type",
                "mpegts",
                "-hls_segment_filename",
                dir.resolve("seg%d.ts").toString(),
                dir.resolve("ffmpeg.m3u8").toString(),
            )
    }

    /** GPU: decoding on it when it supports the codec; otherwise only the device for filters and encoding. */
    private fun hwInput(
        vaapi: String?,
        hwDecode: Boolean,
    ): List<String> =
        when {
            vaapi == null -> emptyList()
            hwDecode ->
                listOf(
                    "-init_hw_device",
                    "vaapi=va:$vaapi",
                    "-filter_hw_device",
                    "va",
                    "-hwaccel",
                    "vaapi",
                    "-hwaccel_output_format",
                    "vaapi",
                )
            else -> listOf("-init_hw_device", "vaapi=va:$vaapi", "-filter_hw_device", "va")
        }

    private fun videoArgs(
        ffmpeg: FfmpegFeatures,
        options: TranscodeOptions,
        vaapi: String?,
        hwDecode: Boolean,
    ): List<String> =
        when {
            options.copyVideo -> listOf("-c:v", "copy")
            vaapi != null ->
                listOf(
                    "-vf",
                    vaapiFilter(options, hwDecode),
                    "-c:v",
                    "h264_vaapi",
                    "-rc_mode",
                    "VBR",
                    "-b:v",
                    "${bitrate(options.maxWidth)}k",
                    "-maxrate",
                    "${bitrate(options.maxWidth) * 3 / 2}k",
                    "-bufsize",
                    "${bitrate(options.maxWidth) * 3}k",
                    "-force_key_frames",
                    "expr:gte(t,n_forced*$SEGMENT_SECONDS)",
                )
            else ->
                listOf(
                    "-vf",
                    videoFilter(ffmpeg, options),
                    "-c:v",
                    "libx264",
                    "-preset",
                    "veryfast",
                    "-crf",
                    "22",
                    "-maxrate",
                    "${bitrate(options.maxWidth) * 3 / 2}k",
                    "-bufsize",
                    "${bitrate(options.maxWidth) * 3}k",
                    "-profile:v",
                    "high",
                    "-pix_fmt",
                    "yuv420p",
                    "-force_key_frames",
                    "expr:gte(t,n_forced*$SEGMENT_SECONDS)",
                    "-sc_threshold",
                    "0",
                )
        }

    /** Target bitrate (kb/s) by width: 1080p 8 Mb/s, 720p 4 Mb/s, smaller 2 Mb/s (mobile, slow connection). */
    internal fun bitrate(maxWidth: Int): Int =
        when {
            maxWidth <= SD_WIDTH -> SD_KBPS
            maxWidth <= HD_WIDTH -> HD_KBPS
            else -> FULL_KBPS
        }

    private const val SD_WIDTH = 854
    private const val HD_WIDTH = 1280
    private const val SD_KBPS = 2000
    private const val HD_KBPS = 4000
    private const val FULL_KBPS = 8000

    /** Codecs Intel/AMD GPUs decode (the others are decoded by the CPU and uploaded to the GPU). */
    private val HW_DECODE = setOf("h264", "hevc", "av1", "vp9", "mpeg2video", "vc1")

    /** The whole chain on the GPU: (frame upload), tone mapping, scaling. */
    internal fun vaapiFilter(
        options: TranscodeOptions,
        hwDecode: Boolean,
    ): String =
        listOfNotNull(
            if (hwDecode) null else "format=nv12,hwupload",
            if (options.toneMap) "tonemap_vaapi=format=nv12:p=bt709:t=bt709:m=bt709" else null,
            "scale_vaapi=w=min(${options.maxWidth}\\,iw):h=-2:format=nv12",
        ).joinToString(",")

    /** Scaling to at most [TranscodeOptions.maxWidth] and, if needed, HDR → SDR tone mapping (BT.709). */
    internal fun videoFilter(
        ffmpeg: FfmpegFeatures,
        options: TranscodeOptions,
    ): String {
        val scale = "scale='min(${options.maxWidth},iw)':-2"
        val tonemap =
            when {
                !options.toneMap -> null
                ffmpeg.tonemapx -> "tonemapx=tonemap=bt2390:desat=0:peak=100:t=bt709:m=bt709:p=bt709:format=yuv420p"
                ffmpeg.zscale ->
                    "zscale=t=linear:npl=100,format=gbrpf32le,zscale=p=bt709,tonemap=tonemap=hable:desat=0," +
                        "zscale=t=bt709:m=bt709:r=tv,format=yuv420p"
                else -> null
            }
        return listOfNotNull(tonemap, scale, "format=yuv420p").joinToString(",")
    }
}
