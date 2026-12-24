/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveCodecsTest {
    @Test
    fun `HEVC and H264 from ffprobe to CODECS`() {
        assertEquals(
            "hvc1.1.6.L120.B0,mp4a.40.2",
            LiveCodecs.fromProbe(
                "codec_name=hevc|profile=Main|codec_type=video|level=120\ncodec_name=mp2|profile=unknown|codec_type=audio|level=-99\n",
            ),
        )
        assertEquals("hvc1.2.4.L150.B0", LiveCodecs.fromProbe("codec_name=hevc|profile=Main 10|codec_type=video|level=150"))
        assertEquals(
            "avc1.640028,mp4a.40.2",
            LiveCodecs.fromProbe(
                "codec_name=h264|profile=High|codec_type=video|level=40\ncodec_name=aac|profile=LC|codec_type=audio|level=-99",
            ),
        )
        assertEquals("avc1.42E01E", LiveCodecs.videoCodec("h264", "Constrained Baseline", 30))
    }

    @Test
    fun `unknown video without CODECS`() {
        assertNull(LiveCodecs.fromProbe("codec_name=mpeg2video|profile=Main|codec_type=video|level=8"))
        assertNull(LiveCodecs.fromProbe(""))
        val master = LiveCodecs.masterPlaylist(null)
        assertTrue(master.startsWith("#EXTM3U") && master.trimEnd().endsWith("index.m3u8") && "CODECS" !in master)
        assertTrue("CODECS=\"avc1.640028\"" in LiveCodecs.masterPlaylist("avc1.640028"))
    }
}
