/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.EventItem
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals

/** Playback events for webhooks from position reports. */
class PlaybackEventsTest {
    private var now = Instant.parse("2026-12-27T20:00:00Z")
    private val sent = mutableListOf<Pair<String, JsonObject>>()
    private val clock =
        object : Clock() {
            override fun getZone() = ZoneOffset.UTC

            override fun withZone(zone: java.time.ZoneId?) = this

            override fun instant() = now
        }
    private val movie = EventItem(7, "movie", "Film", 2024, 1, null, null, null, now)
    private val events = PlaybackEvents({ e, d -> sent += e to d }, { if (it == 7L) movie else null }, clock)

    private fun report(
        position: Long,
        state: String? = null,
        item: Long = 7,
    ) = events.report(PlaybackReport("s1", "Ondřej", "Děti", "TV", item, position, 100_000, state))

    private fun names() = sent.map { it.first }

    @Test
    fun startPauseResumeFinish() {
        report(1_000)
        report(10_000)
        report(12_000, "paused")
        report(12_000, "paused")
        report(13_000)
        report(99_000)
        report(100_000)
        assertEquals(
            listOf("playback.started", "playback.paused", "playback.resumed", "playback.stopped"),
            names(),
            "one event per change; late reports at the end are ignored",
        )
        val stopped = sent.last().second
        assertEquals(true, stopped["finished"]?.jsonPrimitive?.boolean)
        assertEquals(
            "Film",
            stopped["item"]
                ?.jsonObject
                ?.get("title")
                ?.jsonPrimitive
                ?.content,
        )
        assertEquals("Děti", stopped["profile"]?.jsonPrimitive?.content)
    }

    @Test
    fun silentPlayerStops() {
        report(1_000)
        now = now.plus(Duration.ofSeconds(61))
        events.sweep()
        assertEquals(listOf("playback.started", "playback.stopped"), names())
        assertEquals(
            false,
            sent
                .last()
                .second["finished"]
                ?.jsonPrimitive
                ?.boolean,
        )

        sent.clear()
        report(5_000, "paused")
        now = now.plus(Duration.ofMinutes(10))
        events.sweep()
        assertEquals(listOf("playback.started", "playback.paused"), names(), "a paused player waits longer")
        now = now.plus(Duration.ofMinutes(21))
        events.sweep()
        assertEquals("playback.stopped", names().last())
    }

    @Test
    fun anotherTitleAndExplicitStop() {
        report(1_000)
        report(2_000, item = 8)
        report(3_000, "stopped", item = 8)
        assertEquals(listOf("playback.started", "playback.stopped", "playback.started", "playback.stopped"), names())
        assertEquals(
            8,
            sent
                .last()
                .second["item"]
                ?.jsonObject
                ?.get("id")
                ?.jsonPrimitive
                ?.content
                ?.toInt(),
            "unknown title: only its id",
        )
    }
}
