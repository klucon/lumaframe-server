/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LiveTracksTest {
    private val log =
        """
        [hls @ 0x1] Opening 'x' for reading
        Input #0, mpegts, from 'http://example/stream':
          Duration: N/A, start: 1.400000, bitrate: N/A
          Program 1
            Metadata:
              service_name    : Stanice
          Stream #0:0[0x100]: Video: h264 (High) ([27][0][0][0] / 0x001B), yuv420p, 1920x1080, 25 fps
          Stream #0:1[0x101](ces): Audio: aac (LC) ([15][0][0][0] / 0x000F), 48000 Hz, stereo, fltp, 128 kb/s (default)
          Stream #0:2[0x102](eng): Audio: mp2 ([3][0][0][0] / 0x0003), 48000 Hz, stereo, fltp, 192 kb/s
            Metadata:
              title           : Original
          Stream #0:3[0x103](ces): Audio: aac (LC), 48000 Hz, stereo, fltp (visual impaired)
          Stream #0:4[0x104](ces): Subtitle: dvb_subtitle ([6][0][0][0] / 0x0006)
          Stream #0:5[0x105](ces): Subtitle: dvb_teletext ([6][0][0][0] / 0x0006) (hearing impaired)
          Stream #0:1[0x101](ces): Audio: aac (LC) ([15][0][0][0] / 0x000F), 48000 Hz, stereo, fltp, 128 kb/s (default)
        Stream mapping:
          Stream #0:0 -> #0:0 (copy)
        """.trimIndent().lines().map {
            "  " + it
        }

    @Test
    fun tracksFromInputHeader() {
        val parser = LiveTracks.Parser()
        val done =
            log
                .map {
                    it.trimStart().let { t ->
                        if (t.startsWith("Input") ||
                            t.startsWith("Stream mapping")
                        ) {
                            t
                        } else {
                            it
                        }
                    }
                }.indexOfFirst(parser::accept)
        assertTrue(done > 0)
        val tracks = parser.result()
        assertEquals(listOf("ces", "eng", "ces"), tracks.audio.map { it.language })
        assertEquals(listOf(0, 1, 2), tracks.audio.map { it.index })
        assertEquals("Original", tracks.audio[1].title)
        assertEquals(LiveVideo("h264", 1920, 1080, 25.0), tracks.video)
        assertEquals("stereo", tracks.audio[0].channels)
        assertTrue(tracks.audio[0].default)
        assertTrue(tracks.audio[2].accessibility)
        // bitmap dvb_subtitle is not offered, teletext keeps its original order 0:s:1
        assertEquals(1, tracks.subtitles.size)
        assertEquals(1, tracks.subtitles[0].index)
        assertTrue(tracks.subtitles[0].accessibility)
    }

    @Test
    fun commandWithSelectedTracks() {
        val command = LiveCommands.hls("ffmpeg", "http://x", Path.of("/tmp/l"), tracks = LiveCommands.Tracks(2, 1, teletext = true))
        val text = command.joinToString(" ")
        assertTrue("-map 0:a:2?" in text)
        assertTrue("-map 0:s:1 -c:s webvtt" in text)
        assertTrue(text.indexOf("-txt_format text") < text.indexOf("-i http://x"))
        assertTrue("-sn" !in LiveCommands.hls("ffmpeg", "http://x", Path.of("/tmp/l"), tracks = LiveCommands.Tracks(0, 1)))
        assertTrue("-sn" in LiveCommands.hls("ffmpeg", "http://x", Path.of("/tmp/l")))
        assertEquals("", LiveTracks.keySuffix(0, null))
        assertEquals("#a1s0", LiveTracks.keySuffix(1, 0))
    }
}
