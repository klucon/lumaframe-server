/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A recording from a live stream. */
class RecordingFilesTest {
    private val dir = Files.createTempDirectory("lumaframe-recording-test")
    private val stream = LiveStream("s", "m3u:1", "m3u", dir)

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    private fun playlist(vararg segments: Int) {
        segments.forEach { Files.writeString(dir.resolve("live$it.ts"), "$it;") }
        Files.writeString(
            dir.resolve(LiveCommands.PLAYLIST),
            "#EXTM3U\n" + segments.joinToString("") { "#EXTINF:2,\nlive$it.ts\n" },
        )
    }

    @Test
    fun eachSegmentIsStoredOnce() {
        val out = ByteArrayOutputStream()
        val collector = SegmentCollector(stream)
        assertEquals(0, collector.collect(out), "the stream is only starting")
        playlist(8, 9, 10)
        assertEquals(3, collector.collect(out))
        assertEquals(0, collector.collect(out))
        playlist(10, 11, 12)
        Files.delete(dir.resolve("live11.ts"))
        assertEquals(1, collector.collect(out), "a missing segment does not stop the recording")
        assertEquals("8;9;10;12;", out.toString())
    }

    @Test
    fun recordingIsNotViewer() {
        stream.viewers["1:tv"] = 0
        stream.viewers[LiveStream.RECORDER + 5] = 0
        assertEquals(1, stream.viewerCount)
        assertTrue(stream.recorded)
    }

    @Test
    fun programmeTitleAsFile() {
        assertEquals("Kriminálka 1 2 Kdo", RecordingFiles.safeName(" Kriminálka 1/2: Kdo? "))
        assertEquals("_", RecordingFiles.safeName("..."))
        assertTrue(RecordingFiles.safeName("ž".repeat(300)).toByteArray().size <= 120)
    }
}
