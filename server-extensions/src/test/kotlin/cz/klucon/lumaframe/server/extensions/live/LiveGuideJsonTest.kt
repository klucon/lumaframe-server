/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveGuideJsonTest {
    private val from = Instant.parse("2026-12-07T00:00:00Z")
    private val to = Instant.parse("2026-12-10T00:00:00Z")

    private fun json(text: String) = Json.parseToJsonElement(text) as JsonObject

    @Test
    fun programmeFromAddonGuide() {
        val p =
            guideProgramme(
                json(
                    """{"start":"2026-12-07T08:30:00Z","stop":"2026-12-07T09:50:00Z",""" +
                        """"title":" Zprávy ","description":"Popis","year":2024}""",
                ),
                "oneplay.001",
                from,
                to,
            )!!
        assertEquals("oneplay.001", p.epgId)
        assertEquals("Zprávy", p.title)
        assertEquals("Popis", p.description)
        assertEquals(2024, p.year)
        assertEquals(Instant.parse("2026-12-07T09:50:00Z"), p.stop)
        // Invalid: no title, end before start, outside the window, bad time
        assertNull(guideProgramme(json("""{"start":"2026-12-07T08:30:00Z","stop":"2026-12-07T09:50:00Z"}"""), "x", from, to))
        assertNull(guideProgramme(json("""{"start":"2026-12-07T09:30:00Z","stop":"2026-12-07T08:50:00Z","title":"a"}"""), "x", from, to))
        assertNull(guideProgramme(json("""{"start":"2026-12-11T09:30:00Z","stop":"2026-12-11T10:50:00Z","title":"a"}"""), "x", from, to))
        assertNull(guideProgramme(json("""{"start":"včera","stop":"2026-12-07T10:50:00Z","title":"a"}"""), "x", from, to))
    }

    @Test
    fun streamOnlyOnManifestDomain() {
        val domains = listOf("cdn.tv.example.net")
        assertTrue(onManifestDomain("https://cdn.tv.example.net/live/1/index.m3u8?t=1", domains))
        assertTrue(onManifestDomain("https://CDN.tv.example.net:443/live", domains))
        listOf(
            "http://cdn.tv.example.net/live",
            "https://cdn.tv.example.net:8443/live",
            "https://u:p@cdn.tv.example.net/live",
            "https://x.cdn.tv.example.net/live",
            "https://cdn.tv.example.net.evil.org/live",
            "nesmysl",
        ).forEach { assertFalse(onManifestDomain(it, domains), it) }
    }
}
