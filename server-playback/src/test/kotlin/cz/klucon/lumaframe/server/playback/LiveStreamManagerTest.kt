/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LiveStreamManagerTest {
    private val root = Files.createTempDirectory("lumaframe-live-test")

    // FFmpeg stand-in: writes a playlist and a segment into the folder from the last argument and runs until the manager stops it.
    private val fake =
        Files
            .writeString(
                root.resolve("ffmpeg"),
                "#!/bin/sh\nfor a; do out=\"\$a\"; done\nd=\$(dirname \"\$out\")\nprintf 'x' > \"\$d/live0.ts\"\n" +
                    "printf '#EXTM3U\\n#EXTINF:2,\\nlive0.ts\\n#EXTINF:2,\\nlive1.ts\\n' > \"\$out\"\nexec sleep 30\n",
            ).also { check(it.toFile().setExecutable(true)) }

    private val manager = LiveStreamManager(FfmpegFeatures(fake.toString(), false, false), root, idleMillis = 300)

    @AfterTest
    fun cleanUp() {
        manager.stopAll()
        root.toFile().deleteRecursively()
    }

    @Test
    fun viewersShareStationAndConnectionLimit() {
        manager.start()
        val a = manager.open("viewer-a", "xtream:1", "xtream", "http://iptv.example.net/live/u/p/1.ts", 2)
        assertSame(
            a,
            manager.open("viewer-b", "xtream:1", "xtream", "http://iptv.example.net/live/u/p/1.ts", 2),
            "same channel = one stream",
        )
        assertEquals(2, a.viewerCount)
        assertTrue(assertNotNull(manager.playlist(a)).contains("live0.ts"))
        assertNotNull(manager.segment(a, "live0.ts"))
        assertNull(manager.segment(a, "../index.m3u8"), "only the stream's segments")
        assertNull(manager.get(a.id, "cizí"), "only its viewers see the stream")
        manager.open("viewer-c", "xtream:2", "xtream", "http://iptv.example.net/live/u/p/2.ts", 2)
        assertFailsWith<LiveBusyException> { manager.open("viewer-d", "xtream:3", "xtream", "http://iptv.example.net/live/u/p/3.ts", 2) }
        // The viewer switches channel: they are detached from the original one.
        manager.open("viewer-b", "xtream:2", "xtream", "http://iptv.example.net/live/u/p/2.ts", 2)
        assertEquals(1, a.viewerCount)
        manager.close(a.id, "viewer-a")
        assertFalse(a.alive, "a stream without viewers stops")
        assertFalse(Files.exists(a.dir))
        Thread.sleep(400)
        manager.reap()
        assertTrue(manager.active().isEmpty(), "idle viewers are detached")
    }

    @Test
    fun multiViewWindowsKeepTheirStreams() {
        manager.start()
        val url = "http://iptv.example.net/live/u/p/%d.m3u8"
        val tiles = (0..3).map { manager.open(viewOwner("viewer", it), "m3u:$it", "m3u", url.format(it), null) }
        assertTrue(tiles.all { it.alive }, "every window has its own stream")
        assertEquals(4, manager.active().size)
        tiles.forEach { assertSame(it, manager.get(it.id, "viewer"), "the viewer's session sees all their windows") }
        assertNull(manager.get(tiles[1].id, "cizí"))
        // Another channel in window 2 replaces only that window's stream.
        manager.open(viewOwner("viewer", 2), "m3u:9", "m3u", url.format(9), null)
        assertFalse(tiles[2].alive)
        assertTrue(tiles[0].alive && tiles[1].alive && tiles[3].alive)
        manager.close(tiles[3].id, "viewer")
        assertFalse(tiles[3].alive, "closing by the viewer ends the window's stream")
    }

    @Test
    fun commandHasNoUrlOtherThanInput() {
        val args = LiveCommands.hls("ffmpeg", "http://u:p@x/1.ts", root)
        assertEquals(1, args.count { "u:p" in it })
        assertEquals("http://u:p@x/1.ts", args[args.indexOf("-i") + 1])
        assertTrue(args.containsAll(listOf("-c:v", "copy", "aac")))
        // input at real-time pace (only a short initial burst) – segments are not added faster than real time
        assertTrue(args.indexOf("-readrate") in 0 until args.indexOf("-i") && args[args.indexOf("-readrate") + 1] == "1")
        assertTrue(args.indexOf("-readrate_initial_burst") in 0 until args.indexOf("-i"))
        val hevc = LiveCommands.hls("ffmpeg", "http://x/1.ts", root, Video.of("/dev/dri/renderD128"))
        assertTrue(hevc.indexOf("-hwaccel") < hevc.indexOf("-i") && "h264_vaapi" in hevc, "HEVC on the GPU")
        assertTrue("libx264" in LiveCommands.hls("ffmpeg", "http://x/1.ts", root, Video.of(null)), "without a GPU on the CPU")
        val sd = LiveCommands.hls("ffmpeg", "http://x/1.ts", root, Video.of("/dev/dri/renderD128", 854))
        assertTrue(sd.any { "scale_vaapi=w=min(854" in it } && "1200k" in sd && hevc.none { "scale" in it }, "quality scales down")
        assertTrue("-user_agent" !in args, "FFmpeg's default User-Agent")
        val ua = LiveCommands.hls("ffmpeg", "https://x/1.m3u8", root, userAgent = "Lumaframe")
        assertTrue(ua.indexOf("-user_agent") in 0 until ua.indexOf("-i") && ua[ua.indexOf("-user_agent") + 1] == "Lumaframe")
    }
}
