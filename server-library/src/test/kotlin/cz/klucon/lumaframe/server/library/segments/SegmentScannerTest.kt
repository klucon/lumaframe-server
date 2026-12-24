/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library.segments

import cz.klucon.lumaframe.server.storage.MediaSegment
import cz.klucon.lumaframe.server.storage.SegmentStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SegmentScannerTest {
    private fun noise(
        seed: Int,
        size: Int,
    ) = Random(seed).let { r -> IntArray(size) { r.nextInt() } }

    @Test
    fun sharedThemeIsFoundEvenShifted() {
        val theme = noise(1, 400)
        val a = noise(2, 300) + theme + noise(3, 1000)
        // Second episode: the intro elsewhere and with small deviations (different audio encoding).
        val b = noise(4, 900) + IntArray(400) { theme[it] xor (if (it % 3 == 0) 0b101 else 0) } + noise(5, 500)
        val span = assertNotNull(AudioMatch.common(a, b))
        assertEquals(300 * AudioMatch.POINT_SECONDS, span.start, 0.5)
        assertEquals(700 * AudioMatch.POINT_SECONDS, span.end, 0.5)
        assertNull(AudioMatch.agreed(listOfNotNull(AudioMatch.common(noise(6, 2000), noise(7, 2000))), 1), "no shared audio")
    }

    @Test
    fun segmentMustBeConfirmedByNextEpisode() {
        val intro = Span(10.0, 50.0)
        assertEquals(intro, AudioMatch.agreed(listOf(intro, Span(12.0, 45.0)), 3))
        assertNull(AudioMatch.agreed(listOf(intro, Span(300.0, 330.0)), 3), "each episode found something else")
        assertEquals(intro, AudioMatch.agreed(listOf(intro), 1), "a season of two episodes")
        assertNull(AudioMatch.agreed(listOf(Span(0.0, 4.0), Span(0.0, 4.0)), 2), "too short")
    }

    @Test
    fun detectsSeasonAndKeepsManualMarks() =
        TestDatabase.fresh().use { db ->
            db.dataSource.connection.use { c ->
                c.createStatement().use { st ->
                    st.execute("INSERT INTO library (id, name, type) OVERRIDING SYSTEM VALUE VALUES (1, 'Seriály', 'shows')")
                    st.execute(
                        "INSERT INTO item (id, library_id, parent_id, kind, path, title, sort_title, episode_number, seen_scan) " +
                            "OVERRIDING SYSTEM VALUE " +
                            "VALUES (1, 1, NULL, 'season', 's', 's', 's', NULL, 1), (11, 1, 1, 'episode', 'a', 'a', 'a', 1, 1), " +
                            "(12, 1, 1, 'episode', 'b', 'b', 'b', 2, 1), (13, 1, 1, 'episode', 'c', 'c', 'c', 3, 1)",
                    )
                    for (n in 1..3) {
                        st.execute(
                            "INSERT INTO media_file (id, item_id, path, size_bytes, modified_at, media_info) OVERRIDING SYSTEM VALUE " +
                                "VALUES ($n, 1$n, '/m/$n', 100, now(), '{\"durationMs\": 1200000, \"audio\": [{}]}')",
                        )
                    }
                }
            }
            val store = SegmentStore(db.dataSource)
            val theme = noise(1, 300)
            var reads = 0
            val scanner =
                SegmentScanner(store, { path, start, _ ->
                    reads++
                    val n = path.substringAfterLast('/').toInt()
                    if (start == 0.0) noise(n, 100 * n) + theme + noise(n + 10, 500) else noise(n + 20, 800)
                })
            assertEquals(listOf(1L), store.pendingSeasons())
            store.setManual(3, "intro", 5_000L..20_000L)
            store.setManual(2, "intro", null)
            assertEquals(3 to 3, scanner.scanAll())
            assertEquals(6, reads, "each episode's fingerprint is read only once")
            val intro = store.segments(1).single()
            assertEquals(12_384.0, intro.startMs.toDouble(), 600.0)
            assertTrue(intro.kind == "intro" && !intro.manual)
            assertEquals(listOf(MediaSegment("intro", 5_000, 20_000, true)), store.segments(3), "a manual marker wins")
            assertEquals(emptyList(), store.segments(2), "a removed span is not restored")
            assertEquals(emptyList(), store.pendingSeasons(), "finished episodes are not compared again")
        }
}
