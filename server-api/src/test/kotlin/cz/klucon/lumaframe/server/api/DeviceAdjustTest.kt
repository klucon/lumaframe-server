/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlin.test.Test
import kotlin.test.assertEquals

/** The playback offer adjusted by the real tests of the device. */
class DeviceAdjustTest {
    private val request =
        PlaybackRequest(
            containers = listOf("mkv", "mp4"),
            videoCodecs = listOf("h264", "HEVC", "av1"),
            audioCodecs = listOf("aac", "eac3"),
            maxWidth = 3840,
            hdr = true,
            dolbyVision = true,
        )

    @Test
    fun failedTestsAreNotOffered() {
        val tests =
            listOf(
                DeviceTestResult("video:hevc", ok = false),
                DeviceTestResult("video:h264", ok = true),
                DeviceTestResult("audio:eac3", ok = false),
                DeviceTestResult("4k", ok = false),
                DeviceTestResult("dolby-vision", ok = false),
            )
        val adjusted = request.adjustedBy(tests)
        assertEquals(listOf("h264", "av1"), adjusted.videoCodecs)
        assertEquals(listOf("aac"), adjusted.audioCodecs)
        assertEquals(1920, adjusted.maxWidth)
        assertEquals(true, adjusted.hdr)
        assertEquals(false, adjusted.dolbyVision)
        assertEquals(request.containers, adjusted.containers)
    }

    @Test
    fun passedTestsChangeNothing() {
        assertEquals(request, request.adjustedBy(listOf(DeviceTestResult("hdr10", ok = true))))
        assertEquals(request, request.adjustedBy(emptyList()))
        assertEquals(1280, request.copy(maxWidth = 1280).adjustedBy(listOf(DeviceTestResult("4k", ok = false))).maxWidth)
    }
}
