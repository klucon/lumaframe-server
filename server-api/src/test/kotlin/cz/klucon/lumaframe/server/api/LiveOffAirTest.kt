/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.extensions.live.StationView
import cz.klucon.lumaframe.server.storage.LiveChannel
import cz.klucon.lumaframe.server.storage.LiveCheck
import cz.klucon.lumaframe.server.storage.LiveStation
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class LiveOffAirTest {
    private val station = LiveStation(1, "xtreamcodes", null, "KRB", null, null, false, false)

    private fun source(
        id: Long,
        status: String?,
    ) = LiveChannel(
        id,
        "xtreamcodes",
        "c$id",
        null,
        "KRB",
        null,
        null,
        null,
        null,
        null,
        false,
        false,
        stationId = 1,
        check = status?.let { LiveCheck(it, null, null, null, Instant.EPOCH) },
    )

    private fun offAir(vararg statuses: String?) =
        StationView(station, statuses.mapIndexed { i, s -> source(i.toLong(), s) }).toResponse().offAir

    @Test
    fun viewersOnlyStationsWithoutBroadcastingSource() {
        assertEquals(true, offAir("dead", "dead"), "no source broadcasts")
        assertEquals(false, offAir("dead", "ok"), "the backup source broadcasts")
        assertEquals(false, offAir("stall"), "stalls, but broadcasts")
        assertEquals(false, offAir("dead", null), "unchecked source")
    }
}
