/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.playback.ProbeResult
import cz.klucon.lumaframe.server.storage.LiveChannel
import kotlin.test.Test
import kotlin.test.assertEquals

class LiveCheckResultsTest {
    private val saved = linkedMapOf<Long, String>()
    private val results = LiveCheckResults { source, result -> saved[source.id] = result.status }

    private fun add(
        addon: String,
        id: Long,
        status: String,
    ) = results.add(LiveChannel(id, addon, "c$id", null, "S$id", null, null, null, null, null, false, false), ProbeResult(status))

    @Test
    fun wholeAddonOutageIsNotStored() {
        (1L..6L).forEach { add("m3u", it, "dead") }
        add("jiny", 10, "ok")
        add("jiny", 11, "dead")
        assertEquals(mapOf("m3u" to 6), results.finish())
        assertEquals(mapOf(10L to "ok", 11L to "dead"), saved)
    }

    @Test
    fun nonBroadcastingSourcesAreStoredWhenAddonWorks() {
        (1L..6L).forEach { add("m3u", it, "dead") }
        add("m3u", 7, "stall")
        assertEquals(emptyMap(), results.finish())
        assertEquals(7, saved.size)
    }

    @Test
    fun fewSourcesCanReallyBeOffAir() {
        (1L..4L).forEach { add("maly", it, "dead") }
        assertEquals(emptyMap(), results.finish())
        assertEquals(4, saved.size)
    }
}
