/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.wikipedia

import kotlin.test.Test
import kotlin.test.assertEquals

class WikipediaTest {
    @Test
    fun biographyUpToFilmographySection() {
        val text =
            "Úvod.\n\n\n== Život ==\nOdstavec jedna.\nOdstavec dva.\n\n== Ocenění ==\nCena.\n\n" +
                "== Filmografie ==\nFilm 1\n== Odkazy ==\nx"
        assertEquals("Úvod.\n\nOdstavec jedna.\n\nOdstavec dva.\n\nCena.", Wikipedia.lead(text))
    }
}
