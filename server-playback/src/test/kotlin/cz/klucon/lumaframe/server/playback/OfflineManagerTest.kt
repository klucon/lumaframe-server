/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Downloads for the road: the command, progress, limits, ownership and a real conversion. */
class OfflineManagerTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `command makes a small faststart mp4 on the cpu`() {
        val source = OfflineSource(Path.of("/m/film.mkv"), 60_000, audioTrack = 1)
        val cmd = OfflineCommands.mp4(FfmpegFeatures("ffmpeg", false, false), source, OfflineQuality.SD, Path.of("/c/o.mp4"), true)
        assertTrue("libx264" in cmd)
        assertTrue("0:a:1?" in cmd)
        assertTrue("+faststart" in cmd)
        assertEquals("1500k", cmd[cmd.indexOf("-b:v") + 1])
        assertTrue(cmd.any { "min(854" in it })
        val gpu =
            OfflineCommands.mp4(
                FfmpegFeatures("ffmpeg", false, false, "/dev/dri/renderD128"),
                source,
                OfflineQuality.HD,
                Path.of("/c/o.mp4"),
                true,
            )
        assertTrue("h264_vaapi" in gpu)
    }

    @Test
    fun `progress lines are read in milliseconds`() {
        assertEquals(12_345L, OfflineCommands.progressMs("out_time_us=12345000"))
        assertNull(OfflineCommands.progressMs("out_time_us=N/A"))
        assertNull(OfflineCommands.progressMs("frame=12"))
        assertEquals(OfflineQuality.HD, OfflineQuality.of("hd"))
        assertNull(OfflineQuality.of("4k"))
    }

    @Test
    fun `real conversion with limits and ownership`() {
        val features = FfmpegFeatures.detect("ffmpeg")
        assumeTrue(features != null, "FFmpeg is not installed – test skipped")
        val input = dir.resolve("in.mkv")
        val gen =
            ProcessBuilder(
                "ffmpeg",
                "-hide_banner",
                "-loglevel",
                "error",
                "-f",
                "lavfi",
                "-i",
                "testsrc=size=1920x1080:rate=25:duration=3",
                "-f",
                "lavfi",
                "-i",
                "sine=duration=3",
                "-c:v",
                "libx264",
                "-preset",
                "ultrafast",
                "-c:a",
                "aac",
                input.toString(),
            ).redirectErrorStream(true).start()
        assertEquals(0, gen.waitFor())
        var now = 1_000L
        val manager = OfflineManager(features!!.copy(vaapiDevice = null), dir.resolve("cache"), keepMillis = 10_000, perOwner = 2) { now }
        manager.start()
        try {
            val job = manager.add("1#0", 7, OfflineQuality.SD, OfflineSource(input, 3_000))
            assertSame(job, manager.add("1#0", 7, OfflineQuality.SD, OfflineSource(input, 3_000)))
            manager.add("1#0", 8, OfflineQuality.HD, OfflineSource(input, 3_000))
            assertFailsWith<OfflineLimitException> { manager.add("1#0", 9, OfflineQuality.SD, OfflineSource(input, 3_000)) }
            assertNull(manager.get(job.id, "2#0"))
            val deadline = System.currentTimeMillis() + 60_000
            while (job.state != OfflineState.READY &&
                job.state != OfflineState.FAILED &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(100)
            }
            assertEquals(OfflineState.READY, job.state)
            assertEquals(100, job.progress)
            assertTrue((job.sizeBytes ?: 0) > 0)
            now += 20_000
            manager.reap()
            assertNull(manager.get(job.id, "1#0"))
            assertFalse(Files.exists(job.output))
        } finally {
            manager.stopAll()
        }
    }
}
