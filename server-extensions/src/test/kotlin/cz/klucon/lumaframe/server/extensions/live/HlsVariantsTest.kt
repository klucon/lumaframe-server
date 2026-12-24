/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HlsVariantsTest {
    private val base = URI("https://cdn.example.net/live/1/index.m3u8?t=1")

    @Test
    fun highestQualityUpToFullHd() {
        val playlist =
            """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-STREAM-INF:BANDWIDTH=492007,CODECS="avc1.4d4029,mp4a.40.5",RESOLUTION=320x180
            low.m3u8?a=1
            #EXT-X-STREAM-INF:BANDWIDTH=5075007,CODECS="avc1.4d4029,mp4a.40.5",RESOLUTION=1920x1080,FRAME-RATE=25.000
            full.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2075007,RESOLUTION=1280x720
            hd.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=15000000,RESOLUTION=3840x2160
            https://other.example.net/uhd.m3u8
            """.trimIndent()
        assertEquals("https://cdn.example.net/live/1/full.m3u8", HlsVariants.highest(playlist, base))
        assertEquals(
            "https://cdn.example.net/live/1/low.m3u8?a=1",
            HlsVariants.highest("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nlow.m3u8?a=1\n", base),
        )
        // A segment list (not a master playlist) = no variant
        assertNull(HlsVariants.highest("#EXTM3U\n#EXTINF:2.0,\nlive1.ts\n", base))
    }

    @Test
    fun redirectOnlyToSameOriginOrPublicAddress() {
        // neither a redirect nor a variant may lead into the server's internal network (SSRF)
        val origin = URI("http://10.0.0.5:8080/live/index.m3u8")
        assertTrue(HlsVariants.allowed("http://10.0.0.5:8080/live/hd.m3u8", origin), "same origin (IPTV in the LAN)")
        assertFalse(HlsVariants.allowed("http://10.0.0.5:22/x", origin), "another port of an internal address")
        assertFalse(HlsVariants.allowed("http://127.0.0.1:8096/api", origin))
        assertFalse(HlsVariants.allowed("http://192.168.0.1/admin", origin))
        assertFalse(HlsVariants.allowed("https://10.0.0.5:8080/live/hd.m3u8", origin), "another scheme")
        assertFalse(HlsVariants.allowed("file:///etc/passwd", origin))
    }
}
