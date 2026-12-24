/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HlsCommandsTest {
    @Test
    fun segmentListOverWholeDuration() {
        val list = HlsCommands.vodPlaylist(62_500)
        assertEquals(11, Regex("seg\\d+\\.ts").findAll(list).count(), "62.5 s = 10 segments of 6 s + remainder")
        assertTrue("#EXTINF:2.500,\nseg10.ts" in list && list.trimEnd().endsWith("#EXT-X-ENDLIST"), list)
    }

    @Test
    fun vaapiGpuTranscoding() {
        val hw = FfmpegFeatures("ffmpeg", tonemapx = true, zscale = true, vaapiDevice = "/dev/dri/renderD128")
        val dir = Path.of("/tmp/x")
        val hevc = HlsCommands.transcode(hw, TranscodeOptions(Path.of("/f.mkv"), 60_000, toneMap = true, videoCodec = "hevc"), dir, 0)
        assertTrue(hevc.containsAll(listOf("-hwaccel", "vaapi", "h264_vaapi")), hevc.toString())
        assertTrue(
            hevc.any {
                it.startsWith("tonemap_vaapi") && "scale_vaapi=w=min(1920\\,iw)" in it
            },
            "decoding, tone mapping and scaling on the GPU",
        )
        val divx = HlsCommands.transcode(hw, TranscodeOptions(Path.of("/f.avi"), 60_000, videoCodec = "mpeg4"), dir, 0)
        assertFalse("-hwaccel" in divx, "the CPU decodes an old format")
        assertTrue(divx.any { it.startsWith("format=nv12,hwupload") } && "h264_vaapi" in divx)
        val cpu = HlsCommands.transcode(hw, TranscodeOptions(Path.of("/f.mkv"), 60_000, videoCodec = "hevc", hardware = false), dir, 0)
        assertTrue("libx264" in cpu && "h264_vaapi" !in cpu, "the CPU after a GPU failure")
        val swDecode = HlsCommands.transcode(hw, TranscodeOptions(Path.of("/f.mkv"), 60_000, videoCodec = "hevc", hwDecode = false), dir, 0)
        assertTrue("-hwaccel" !in swDecode && "h264_vaapi" in swDecode, "decoding on the CPU, encoding on the GPU")
        assertTrue(swDecode.any { it.startsWith("format=nv12,hwupload") })
    }

    @Test
    fun toneMappingByAvailableFilter() {
        val hdr = TranscodeOptions(Path.of("/x.mkv"), 1000, toneMap = true)
        assertTrue("tonemapx" in HlsCommands.videoFilter(FfmpegFeatures("ffmpeg", tonemapx = true, zscale = true), hdr))
        assertTrue("tonemap=tonemap=hable" in HlsCommands.videoFilter(FfmpegFeatures("ffmpeg", tonemapx = false, zscale = true), hdr))
        assertFalse("tonemap" in HlsCommands.videoFilter(FfmpegFeatures("ffmpeg", true, true), hdr.copy(toneMap = false)))
    }
}

/** Transcoding with real FFmpeg over a short clip (skipped when FFmpeg is missing). */
class TranscodeManagerTest {
    private val dir: Path = createTempDirectory("lumaframe-transcode")
    private var manager: TranscodeManager? = null

    @AfterTest
    fun cleanUp() {
        manager?.stopAll()
        dir.toFile().deleteRecursively() // only the test's own temporary folder
    }

    private fun clip(): Path {
        val features = FfmpegFeatures.detect("ffmpeg")
        assumeTrue(features != null, "FFmpeg is not installed – test skipped")
        val clip = dir.resolve("klip.mkv")
        val p =
            ProcessBuilder(
                "ffmpeg",
                "-v",
                "error",
                "-f",
                "lavfi",
                "-i",
                "testsrc2=s=1280x720:d=60:r=24",
                "-f",
                "lavfi",
                "-i",
                "sine=duration=60",
                "-c:v",
                "libx264",
                "-preset",
                "ultrafast",
                "-c:a",
                "aac",
                "-shortest",
                clip.toString(),
            ).start()
        check(p.waitFor() == 0)
        manager = TranscodeManager(features, dir.resolve("cache")).also { it.start() }
        return clip
    }

    @Test
    fun onDemandSegmentTranscodingAndRestartOnSeek() {
        val clip = clip()
        val m = manager!!
        val s = m.open("a", TranscodeOptions(clip, 60_000, maxWidth = 640))
        assertEquals(10, Regex("seg\\d+\\.ts").findAll(m.playlist(s)!!).count())
        val first = assertNotNull(m.segment(s, 0))
        assertTrue(Files.size(first) > 0)
        // seeking far ahead: the transcode restarts from segment 8, segment 8 starts at 48 s
        assertNotNull(m.segment(s, 8))
        assertEquals(8, s.startSegment)
        assertEquals(null, m.get(s.id, "cizí"), "another viewer's session is not visible")
        m.close(s.id, "a")
        assertFalse(Files.exists(s.dir), "the transcode files are deleted after stopping")
    }

    @Test
    fun remuxCopiesVideo() {
        val clip = clip()
        val m = manager!!
        val s = m.open("b", TranscodeOptions(clip, 60_000, copyVideo = true), startMs = 30_000)
        assertFalse(s.vod)
        assertTrue(m.playlist(s)!!.contains("seg0.ts"))
        assertNotNull(m.segment(s, 0))
    }
}
