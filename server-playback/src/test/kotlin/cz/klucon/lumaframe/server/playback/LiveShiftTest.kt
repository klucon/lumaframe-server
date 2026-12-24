/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveShiftTest {
    private val root = Files.createTempDirectory("lumaframe-shift-test")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun stream(
        name: String,
        count: Int,
        seconds: Double = 2.0,
        bytes: Int = 10,
    ): LiveStream {
        val dir: Path = Files.createDirectories(root.resolve(name))
        repeat(count) {
            Files.write(dir.resolve("live$it.ts"), ByteArray(bytes))
            Files.writeString(dir.resolve("index$it.vtt"), "WEBVTT")
        }
        Files.writeString(dir.resolve(LiveCommands.PLAYLIST), list(0 until count, seconds))
        return LiveStream(name, "iptv:$name", "iptv", dir)
    }

    private fun list(
        numbers: IntRange,
        seconds: Double = 2.0,
    ) = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:${numbers.first}\n" +
        numbers.joinToString("") { "#EXTINF:$seconds,\nlive$it.ts\n" }

    private fun LiveStream.files() = dir.toFile().list()!!.count { it.endsWith(".ts") }

    private fun shift(
        max: Long = 1_000_000,
        usable: Long = 1_000_000,
    ) = LiveShift(max, 0) { usable }

    @Test
    fun playlistIsTrimmedAndOrderContinues() {
        assertEquals(list(7..9), LivePlaylist.from(list(3..9), 7))
        assertEquals(list(3..9), LivePlaylist.from(list(3..9), 0))
        val gap = "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2,\nlive1.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:3.5,\nlive2.ts\n"
        assertEquals("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:2\n#EXT-X-DISCONTINUITY\n#EXTINF:3.5,\nlive2.ts\n", LivePlaylist.from(gap, 2))
        assertEquals(listOf(1 to 2.0, 2 to 3.5), LivePlaylist.segments(gap))
        assertEquals(
            "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:5\n#EXTINF:2,\nindex5.vtt\n",
            LivePlaylist.from("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:4\n#EXTINF:2,\nindex4.vtt\n#EXTINF:2,\nindex5.vtt\n", 5),
        )
    }

    @Test
    fun longPlaylistOnlyOnRequest() {
        val s = stream("a", 100)
        s.allowShift("tv", true)
        assertEquals(100, LivePlaylist.segments(s.visible("tv", list(0..99))).size)
        assertEquals(LiveCommands.WINDOW, LivePlaylist.segments(s.visible("web", list(0..99))).size)
        s.allowShift("tv", false)
        assertFalse(s.shifted)
        assertEquals(LiveCommands.WINDOW, LivePlaylist.segments(s.visible("tv", list(0..99))).size)
    }

    @Test
    fun withoutTimeShiftOnlyShortWindowStays() {
        val plain = stream("a", 100)
        val shifted = stream("b", 100).also { it.shifters.add("tv") }
        shift().prune(listOf(plain, shifted))
        assertTrue(plain.files() in LiveCommands.WINDOW..LiveCommands.WINDOW + 8, "left: ${plain.files()}")
        assertFalse(Files.exists(plain.dir.resolve("index10.vtt")), "subtitles are deleted with segments")
        assertEquals(100, shifted.files())
    }

    @Test
    fun atMostOneHourBack() {
        val s = stream("a", 100, seconds = 60.0).also { it.shifters.add("tv") }
        shift().prune(listOf(s))
        assertEquals(40, s.firstSegment, "sixty one-minute segments")
    }

    @Test
    fun diskSpaceTrimsLargestStream() {
        val big = stream("a", 100, bytes = 100).also { it.shifters.add("tv") }
        val small = stream("b", 100, bytes = 10).also { it.shifters.add("web") }
        shift(max = 6_000).prune(listOf(big, small))
        assertEquals(50, big.firstSegment)
        assertEquals(0, small.firstSegment)
        LiveShift(1_000_000, 5_000) { 0 }.prune(listOf(big, small))
        assertTrue(big.files() >= LiveCommands.WINDOW && small.files() >= LiveCommands.WINDOW, "live streaming runs even with a full disk")
        assertTrue(small.files() < 30)
    }
}
