/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class XmltvTest {
    @Test
    fun onlyRequestedStationsInWindowWithoutEntities() {
        val xml =
            """<?xml version="1.0" encoding="utf-8" ?><!DOCTYPE tv SYSTEM "xmltv.dtd">
            <tv><channel id="CT1.cz"><display-name>ČT1</display-name></channel>
            <programme start="20261122200000 +0100" stop="20261122210000 +0100" channel="CT1.cz">
              <title lang="cs">Události</title><desc>Zprávy &amp; počasí</desc><category>news</category></programme>
            <programme start="20261122210000 +0100" stop="20261122220000 +0100" channel="Jina.de"><title>Nein</title></programme>
            <programme start="20261120200000 +0100" stop="20261120210000 +0100" channel="CT1.cz"><title>Staré</title></programme>
            <programme start="vadný" stop="20261122230000 +0100" channel="CT1.cz"><title>Bez začátku</title></programme>
            </tv>"""
        val list =
            Xmltv.programmes(
                xml.byteInputStream(),
                setOf("CT1.cz"),
                Instant.parse("2026-11-22T00:00:00Z"),
                Instant.parse("2026-11-23T00:00:00Z"),
            )
        assertEquals(1, list.size)
        val p = list.single()
        assertEquals("Události", p.title)
        assertEquals("Zprávy & počasí", p.description)
        assertEquals(Instant.parse("2026-11-22T19:00:00Z"), p.start)
    }

    @Test
    fun programmeDetails() {
        // subtitle, genre (the first), year and episode number (onscreen wins, otherwise xmltv_ns from zero)
        val xml =
            """<tv><programme start="20261122200000 +0100" stop="20261122210000 +0100" channel="A">
              <title>Seriál</title><sub-title>Pilot</sub-title><category>drama</category><category>krimi</category>
              <date>2019-05-01</date><episode-num system="xmltv_ns">1.4.0/1</episode-num></programme>
            <programme start="20261122210000 +0100" stop="20261122220000 +0100" channel="A">
              <title>Jiný</title><episode-num system="xmltv_ns">1.4.</episode-num><episode-num system="onscreen">Díl 12</episode-num></programme>
            </tv>"""
        val list =
            Xmltv.programmes(
                xml.byteInputStream(),
                setOf("A"),
                Instant.parse("2026-11-22T00:00:00Z"),
                Instant.parse("2026-11-23T00:00:00Z"),
            )
        assertEquals(listOf("Pilot", null), list.map { it.subtitle })
        assertEquals("drama", list[0].category)
        assertEquals(2019, list[0].year)
        assertEquals(listOf("S2E5", "Díl 12"), list.map { it.episode })
        assertEquals("E3", Xmltv.episode(mapOf("episode-num:xmltv_ns" to ".2.")))
        assertEquals(null, Xmltv.episode(mapOf("episode-num:xmltv_ns" to "..")))
    }

    @Test
    fun overlappingProgrammesOfSameStationAreSkipped() {
        fun p(
            start: Int,
            stop: Int,
            title: String,
        ) = cz.klucon.lumaframe.server.storage.LiveProgramme(
            "CT1.cz",
            Instant.parse("2026-11-22T00:00:00Z").plusSeconds(start * 60L),
            Instant.parse("2026-11-22T00:00:00Z").plusSeconds(stop * 60L),
            title,
            null,
        )
        val kept = Xmltv.withoutOverlaps(listOf(p(0, 30, "A"), p(10, 40, "Duplicitní"), p(30, 60, "B"), p(30, 45, "B2"), p(60, 90, "C")))
        assertEquals(listOf("A", "B2", "C"), kept.map { it.title }, "with the same start the shorter one")
    }
}
