/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Reporting a playback problem. */
class PlaybackReportTest {
    @Test
    fun messageIsOnOneLineAndTruncated() {
        val report =
            PlaybackReportRequest(
                "Stanice\n1",
                listOf(PlaybackReportDetail("Zdroj", "a\t b"), PlaybackReportDetail("Chyba", "x".repeat(500))),
            )
        assertEquals("Stanice 1 (eva) · Zdroj: a b · Chyba: ${"x".repeat(160)}", reportMessage("eva", report))
    }

    @Test
    fun reportCountIsLimitedPerUser() {
        var now = 0L
        val limiter = ReportLimiter(max = 2, windowMillis = 100) { now }
        assertTrue(limiter.allow(1) && limiter.allow(1))
        assertFalse(limiter.allow(1))
        assertTrue(limiter.allow(2))
        now = 101
        assertTrue(limiter.allow(1))
    }
}
