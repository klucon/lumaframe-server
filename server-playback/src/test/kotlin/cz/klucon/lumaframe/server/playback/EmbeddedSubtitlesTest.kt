/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmbeddedSubtitlesTest {
    @Test
    fun bitrateByWidth() {
        assertEquals(8000, HlsCommands.bitrate(1920))
        assertEquals(4000, HlsCommands.bitrate(1280))
        assertEquals(2000, HlsCommands.bitrate(854))
    }

    @Test
    fun embeddedSubtitlesToWebVtt() {
        val ffmpeg = System.getenv("LUMAFRAME_FFMPEG") ?: "ffmpeg"
        val available = runCatching { ProcessBuilder(ffmpeg, "-version").start().waitFor() == 0 }.getOrDefault(false)
        assumeTrue(available, "FFmpeg is not available")
        val dir = createTempDirectory("lumaframe-subs")
        try {
            val srt = dir.resolve("cs.srt")
            Files.writeString(srt, "1\n00:00:00,500 --> 00:00:01,500\nŽluťoučký kůň\n")
            val mkv = dir.resolve("film.mkv")
            val p =
                ProcessBuilder(
                    ffmpeg,
                    "-v",
                    "error",
                    "-f",
                    "lavfi",
                    "-i",
                    "color=c=black:s=64x64:d=2",
                    "-i",
                    srt.toString(),
                    "-map",
                    "0",
                    "-map",
                    "1",
                    "-c:v",
                    "libx264",
                    "-c:s",
                    "srt",
                    mkv.toString(),
                ).redirectErrorStream(true).start()
            p.inputStream.readAllBytes()
            assumeTrue(p.waitFor() == 0, "could not create the test MKV")
            val subs = EmbeddedSubtitles(ffmpeg, dir.resolve("cache"))
            val vtt = assertNotNull(subs.vtt(1, mkv, 0, "subrip"))
            val text = Files.readString(vtt)
            assertTrue(text.startsWith("WEBVTT") && "Žluťoučký kůň" in text, text)
            assertEquals(vtt, subs.vtt(1, mkv, 0, "subrip"), "second time from the cache")
            assertNull(subs.vtt(1, mkv, 0, "hdmv_pgs_subtitle"), "image subtitles cannot be converted")
            assertNull(subs.vtt(1, mkv, 5, "subrip"), "a non-existent track")
        } finally {
            dir.toFile().deleteRecursively() // only the test's own temporary folder
        }
    }
}
