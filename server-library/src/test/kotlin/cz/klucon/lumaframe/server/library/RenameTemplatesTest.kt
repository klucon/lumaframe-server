/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import cz.klucon.lumaframe.server.library.renamer.RenameTemplates
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RenameTemplatesTest {
    @Test
    fun movieFolderName() {
        assertEquals("Pelíšky (1999) {tmdb-8834}", RenameTemplates.movieBase("Pelíšky", 1999, "8834"))
        assertEquals("Film - podtitul (2020) {tmdb-1}", RenameTemplates.movieBase("Film: podtitul", 2020, "1"))
    }

    @Test
    fun forgedTmdbIdDoesNotGetIntoPath() {
        // an ID from the NFO must not lead the path outside the library
        listOf("1/../../../../tmp/x", "../x", "12a", "", " 1", "1\n2").forEach { id ->
            assertFailsWith<IllegalArgumentException>(id) { RenameTemplates.movieBase("Film", 2020, id) }
        }
    }
}
