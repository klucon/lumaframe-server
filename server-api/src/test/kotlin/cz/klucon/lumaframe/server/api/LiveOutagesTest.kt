/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlin.test.Test
import kotlin.test.assertEquals

/** A live TV provider outage based on viewer failures. */
class LiveOutagesTest {
    private var now = 0L
    private val changes = mutableListOf<Pair<String, Boolean>>()
    private val outages =
        LiveOutages(minStations = 2, windowMillis = 1000, clock = { now }).also {
            it.onChange =
                { p, out -> changes += p to out }
        }

    @Test
    fun outageOnlyAfterSeveralStations() {
        outages.failed("a", "1")
        outages.failed("a", "1")
        outages.failed("b", "2")
        assertEquals(emptyList(), changes, "one channel is not an outage")
        outages.failed("a", "2")
        outages.failed("a", "3")
        assertEquals(listOf("a" to true), changes, "the outage is reported once")
        outages.ok("a")
        outages.ok("a")
        assertEquals(listOf("a" to true, "a" to false), changes)
    }

    @Test
    fun oldAndInterruptedAreNotCounted() {
        outages.failed("a", "1")
        now = 2000
        outages.failed("a", "2")
        outages.ok("a")
        outages.failed("a", "3")
        assertEquals(listOf("a" to false), changes)
    }
}
