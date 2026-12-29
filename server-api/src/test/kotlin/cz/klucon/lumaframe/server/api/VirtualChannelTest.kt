/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.VirtualEntry
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** #444: the order of a virtual channel and its non-stop programme. */
class VirtualChannelTest {
    private val min = 60_000L

    @Test
    fun seriesInOrderInterleavedWithFilms() {
        val entries =
            listOf(
                VirtualEntry(1, null, null, null, 90 * min),
                VirtualEntry(2, null, null, null, 100 * min),
                VirtualEntry(12, 10, 1, 2, 25 * min),
                VirtualEntry(11, 10, 1, 1, 25 * min),
                VirtualEntry(13, 10, 2, 1, 25 * min),
            )
        val order = virtualOrder(entries, 7)
        assertEquals(entries.map { it.itemId }.toSet(), order.map { it.itemId }.toSet())
        val episodes = order.filter { it.seriesId == 10L }.map { it.itemId }
        assertEquals(listOf(11L, 12L, 13L), episodes, "episodes in order")
        assertEquals(order, virtualOrder(entries.reversed(), 7), "the same channel always gives the same order")
        // one round = each film and the series once; the series does not run three times in a row at the start
        assertTrue(order.take(3).count { it.seriesId == 10L } == 1, order.toString())
    }

    @Test
    fun programmeRepeatsNonStop() {
        val order = listOf(VirtualEntry(1, null, null, null, 60 * min), VirtualEntry(2, null, null, null, 30 * min))
        val anchor = Instant.parse("2026-12-27T00:00:00Z")
        // 3 h 10 min later: two full cycles (3 h), the first film runs since 3:00
        val now = anchor.plusSeconds(3 * 3600 + 600)
        val slots = virtualSchedule(order, anchor, now, now.plusSeconds(2 * 3600))
        assertEquals(1L, slots.first().itemId)
        assertEquals(anchor.plusSeconds(3 * 3600), slots.first().start)
        // until 5:10: the film 3:00–4:00, the episode 4:00–4:30, the film again 4:30–5:30
        assertEquals(listOf(1L, 2L, 1L), slots.map { it.itemId })
        assertTrue(slots.zipWithNext().all { (a, b) -> a.stop == b.start })
        assertEquals(emptyList(), virtualSchedule(emptyList(), anchor, now, now.plusSeconds(60)))
    }
}
