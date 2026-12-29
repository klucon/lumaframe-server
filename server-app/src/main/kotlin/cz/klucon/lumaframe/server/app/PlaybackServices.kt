/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import cz.klucon.lumaframe.server.platform.AppConfig
import cz.klucon.lumaframe.server.platform.HostEnvironment
import cz.klucon.lumaframe.server.playback.FfmpegFeatures
import cz.klucon.lumaframe.server.playback.OfflineManager
import cz.klucon.lumaframe.server.playback.TranscodeManager
import org.slf4j.LoggerFactory

/** HLS transcoding when FFmpeg is available (jellyfin-ffmpeg in the image). */
internal fun transcodes(config: AppConfig): TranscodeManager? {
    val features = FfmpegFeatures.detect(config.ffmpeg, HostEnvironment.detect().renderNodes)
    if (features == null) {
        LoggerFactory
            .getLogger(
                "cz.klucon.lumaframe.server",
            ).warn("FFmpeg ({}) is not available – transcoding for browsers is disabled", config.ffmpeg)
        return null
    }
    LoggerFactory.getLogger("cz.klucon.lumaframe.server").info(
        "Transcoding for browsers: {}",
        features.vaapiDevice?.let { "GPU (VAAPI $it)" } ?: "CPU (hardware acceleration not available)",
    )
    return TranscodeManager(features, config.cacheDir).also { m ->
        m.start()
        Runtime.getRuntime().addShutdownHook(Thread { m.stopAll() })
    }
}

/** Downloads for the road with the same FFmpeg as transcoding. */
internal fun offline(
    transcodes: TranscodeManager?,
    config: AppConfig,
    allowed: () -> Boolean = { true },
): OfflineManager? =
    transcodes?.features?.let { features ->
        OfflineManager(features, config.cacheDir, allowed = allowed).also { m ->
            m.start()
            Runtime.getRuntime().addShutdownHook(Thread { m.stopAll() })
        }
    }
