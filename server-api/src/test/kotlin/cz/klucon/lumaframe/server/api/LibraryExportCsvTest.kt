/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.ExportedItem
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** CSV of the library export: quoting, lists and protection against spreadsheet formulas. */
class LibraryExportCsvTest {
    private fun item(
        title: String,
        genres: List<String> = emptyList(),
    ) = ExportedItem(
        id = 1,
        kind = "movie",
        title = title,
        originalTitle = null,
        year = 1999,
        plot = null,
        addedAt = Instant.parse("2026-12-27T10:00:00Z"),
        genres = genres,
        externalIds = mapOf("imdb" to "tt0133093", "tmdb" to "603"),
        episodes = null,
        watchedEpisodes = null,
        played = true,
        playCount = 2,
        lastPlayedAt = null,
        positionMs = 0,
    )

    @Test
    fun quotingAndLists() {
        val lines = listOf(item("Matrix, \"The\"", listOf("Akční", "Sci-fi"))).toCsv().lines()
        assertTrue(lines[0].startsWith("\uFEFFid,kind,title"), "BOM and header")
        assertEquals(
            "1,movie,\"Matrix, \"\"The\"\"\",,1999,Akční; Sci-fi,imdb=tt0133093; tmdb=603,,,true,2,,2026-12-27T10:00:00Z",
            lines[1],
        )
    }

    @Test
    fun formulasAreNotExecuted() {
        val line = listOf(item("=HYPERLINK(\"x\")")).toCsv().lines()[1]
        assertTrue(line.contains("\"'=HYPERLINK(\"\"x\"\")\""), line)
    }
}
