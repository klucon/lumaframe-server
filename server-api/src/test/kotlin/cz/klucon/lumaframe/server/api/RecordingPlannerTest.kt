/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.LiveProgramme
import cz.klucon.lumaframe.server.storage.RecordedProgramme
import cz.klucon.lumaframe.server.storage.Recording
import cz.klucon.lumaframe.server.storage.RecordingStatus
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Recording planning: a shifted programme, overlapping recordings and the action menu. */
class RecordingPlannerTest {
    private val start = Instant.parse("2026-12-14T19:00:00Z")
    private val options = RecordingOptions(Path.of("/n"), Duration.ofMinutes(2), Duration.ofMinutes(10), 1, emptySet())

    private fun recording(
        id: Long,
        station: Long,
        minutes: Long,
    ) = Recording(
        id,
        1,
        null,
        station,
        "S$station",
        RecordedProgramme("Zprávy", start.plus(Duration.ofMinutes(minutes)), start.plus(Duration.ofMinutes(minutes + 60))),
        RecordingStatus.SCHEDULED,
        createdAt = start,
    )

    private fun programme(
        title: String,
        minutes: Long,
    ) = LiveProgramme("e", start.plus(Duration.ofMinutes(minutes)), start.plus(Duration.ofMinutes(minutes + 60)), title, null)

    @Test
    fun shiftedProgramme() {
        val r = recording(1, 1, 0)
        assertEquals(
            20,
            Duration.between(start, movedProgramme(r, listOf(programme("Film", 0), programme("Zprávy", 20)))?.start).toMinutes(),
        )
        assertEquals(
            start,
            movedProgramme(r, listOf(programme("Zprávy", -30), programme("Zprávy", 0)))?.start,
            "the same start takes priority",
        )
        assertNull(movedProgramme(r, listOf(programme("Zprávy", 240))), "a later broadcast is another episode")
    }

    @Test
    fun concurrencyOverProviderLimit() {
        val list = listOf(recording(1, 1, 0), recording(2, 2, 65), recording(3, 3, 300), recording(4, 1, 30))
        assertEquals(
            setOf(1L, 2L, 4L),
            conflicts(list, options, { "m3u" }, { 1 }),
            "because of padding even consecutive programmes overlap",
        )
        assertEquals(emptySet(), conflicts(list, options, { "m3u" }, { 2 }), "two programmes of the same channel share a connection")
        assertEquals(emptySet(), conflicts(list, options, { "m3u" }, { null }), "unknown limit")
        assertEquals(emptySet(), conflicts(list.take(2), options, { if (it.stationId == 1L) "m3u" else "xtream" }, { 1 }))
    }

    @Test
    fun recordingActions() {
        fun ids(
            from: Long,
            to: Long,
            state: RecordState?,
        ) = programmeActions(start.plusSeconds(from), start.plusSeconds(to), false, start, state).map { it.id }
        val off = RecordState(recorded = false, repeated = false)
        assertEquals(listOf("remind", "evening-add", "record", "record-all", "search", "info"), ids(60, 120, off))
        assertEquals(listOf("watch", "record-cancel", "record-all-cancel", "search", "info"), ids(-60, 60, RecordState(true, true)))
        assertEquals(listOf("search", "info"), ids(-120, -60, off), "a finished programme cannot be recorded")
        assertEquals(listOf("watch", "record", "favorite-add", "info"), stationActions(false, off).map { it.id })
    }
}
