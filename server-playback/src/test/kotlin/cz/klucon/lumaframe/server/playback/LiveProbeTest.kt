/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import kotlin.test.Test
import kotlin.test.assertEquals

class LiveProbeTest {
    private fun seconds(vararg pairs: Pair<Double, Double>) =
        pairs.map { (wall, stream) ->
            (wall * 1000).toLong() to
                (stream * 1_000_000).toLong()
        }

    @Test
    fun smoothFrozenAndOffAir() {
        val smooth = seconds(1.0 to 2.0, 5.0 to 6.0, 9.0 to 10.0, 14.5 to 15.5, 24.5 to 25.5)
        assertEquals("ok", LiveProbe.evaluate(smooth, 25_000))
        // A real provider pattern (H265): a 60 s burst, then after ~10 s every ~12 s.
        val chunked = seconds(2.5 to 60.1, 4.5 to 60.1, 8.5 to 69.4, 12.5 to 69.4, 16.5 to 69.4, 20.5 to 80.0, 24.5 to 80.0)
        assertEquals("ok", LiveProbe.evaluate(chunked, 25_000), "data in chunks = streaming")
        val burst = seconds(1.0 to 30.0, 2.0 to 36.0, 9.0 to 36.0, 14.5 to 36.0, 24.5 to 36.0)
        assertEquals("stall", LiveProbe.evaluate(burst, 25_000), "an initial burst and then nothing")
        assertEquals("dead", LiveProbe.evaluate(seconds(1.0 to 0.0), 25_000))
        assertEquals("dead", LiveProbe.evaluate(emptyList(), 9_000), "connection failed")
        val ended = seconds(1.0 to 1.0, 3.0 to 3.0)
        assertEquals("stall", LiveProbe.evaluate(ended, 4_000), "the stream ended (FFmpeg ended early)")
    }
}
