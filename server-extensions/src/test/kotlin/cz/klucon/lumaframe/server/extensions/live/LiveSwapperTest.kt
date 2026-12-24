/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import cz.klucon.lumaframe.server.storage.LiveChannel
import cz.klucon.lumaframe.server.storage.LiveStation
import kotlin.test.Test
import kotlin.test.assertEquals

/** Provider swap: only an exact match, ambiguous and similar names stay for manual assignment. */
class LiveSwapperTest {
    private var next = 0L

    private fun station(
        id: Long,
        addon: String,
        name: String,
        custom: String? = null,
    ) = LiveStation(id, addon, null, name, custom, null, false, false)

    private fun source(
        station: Long,
        addon: String,
        name: String,
        epg: String? = null,
        missing: Boolean = false,
    ) = LiveChannel(++next, addon, "c$next", null, name, null, null, epg, null, null, false, missing, stationId = station)

    @Test
    fun pairsExactMatches() {
        val stations =
            listOf(
                station(1, "old", "Alfa"),
                station(2, "old", "Beta", custom = "Moje Beta"),
                station(3, "old", "Gama"),
                station(4, "old", "Delta"),
                station(10, "new", "Alfa HD"),
                station(11, "new", "moje beta"),
                station(12, "new", "Gama+"),
                station(13, "new", "Delta"),
                station(14, "new", "Delta"),
                station(20, "old", "Hotovo"),
            ).associateBy { it.id }
        val channels =
            listOf(
                source(1, "old", "Alfa", epg = "alfa.tv", missing = true),
                source(10, "new", "Alfa HD", epg = "ALFA.tv"),
                source(2, "old", "Beta"),
                source(11, "new", "moje beta"),
                source(3, "old", "Gama"),
                source(12, "new", "Gama+"),
                source(4, "old", "Delta"),
                source(13, "new", "Delta"),
                source(14, "new", "Delta"),
                source(20, "old", "Hotovo"),
                source(20, "new", "Hotovo"),
            )
        val swap = LiveSwapper.plan("old", "new", stations, channels)
        assertEquals(listOf(1L to 10L, 2L to 11L), swap.pairs.map { it.old.station.id to it.new.station.id }.sortedBy { it.first })
        assertEquals(listOf("epg", "name"), swap.pairs.sortedBy { it.old.station.id }.map { it.by })
        assertEquals(setOf(3L, 4L), swap.unmatched.map { it.station.id }.toSet(), "Gama+ is not an exact match, Delta is there twice")
        assertEquals(setOf(12L, 13L, 14L), swap.unused.map { it.station.id }.toSet())
        assertEquals(1, swap.done)
    }
}
