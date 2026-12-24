/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.LiveProgramme
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class MergeGuidesTest {
    private fun p(
        epg: String,
        from: String,
        to: String,
        title: String,
    ) = LiveProgramme(epg, Instant.parse("2026-11-22T$from:00Z"), Instant.parse("2026-11-22T$to:00Z"), title, null)

    @Test
    fun dailyCtDEveningArt() {
        val decko =
            listOf(
                p("d", "09:00", "12:00", "Ráno"),
                p("d", "12:00", "15:00", "Odpoledne"),
                p("d", "15:00", "18:47", "Kreslené"),
                p("d", "18:47", "19:00", "Večerníček"),
            )
        // The second source has ČT art in the evening, but also a slightly shifted daytime guide (must not be duplicated).
        val art =
            listOf(
                p("a", "11:55", "12:05", "Posunutý"),
                p("a", "18:50", "18:58", "Krátká mezera"),
                p("a", "19:00", "21:00", "Události v kultuře"),
            )
        assertEquals(
            listOf("Ráno", "Odpoledne", "Kreslené", "Večerníček", "Události v kultuře"),
            mergeGuides(listOf(decko, art)).map { it.title },
        )
    }

    @Test
    fun overnightFillerIsTrimmedAndEveningGuideFilled() {
        // Real data: the last programme of ČT :D "lasts" until morning, the last one of ČT art until evening.
        val decko = listOf(p("d", "18:42", "18:47", "Zvířáci"), p("d", "18:47", "23:59", "Pat a Mat kutí"))
        val art =
            listOf(p("a", "04:10", "18:59", "Výplň art"), p("a", "19:00", "19:13", "Události v kultuře"), p("a", "19:13", "21:15", "Film"))
        val merged = mergeGuides(listOf(decko, art))
        assertEquals(listOf("Zvířáci", "Pat a Mat kutí", "Události v kultuře", "Film"), merged.map { it.title })
        assertEquals(Instant.parse("2026-11-22T19:00:00Z"), merged[1].stop, "filler shortened to the start of the evening programme")
    }

    @Test
    fun firstSourceWinsAndEmptySourceIsHarmless() {
        val a = listOf(p("a", "10:00", "11:00", "A"))
        val b = listOf(p("b", "10:00", "11:00", "B"), p("b", "12:00", "13:00", "B2"))
        assertEquals(listOf("A", "B2"), mergeGuides(listOf(emptyList(), a, b)).map { it.title })
    }
}
