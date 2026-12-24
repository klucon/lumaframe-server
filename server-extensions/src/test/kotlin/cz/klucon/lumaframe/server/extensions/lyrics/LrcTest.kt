/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.lyrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LrcTest {
    @Test
    fun timesOffsetMultipleTimesAndWords() {
        val text =
            """
            [ar:Interpret]
            [offset:+500]
            [00:12.50]První řádek
            [00:05.00][01:05.2]Refrén
            [00:20.123]<00:20.50>Slovo <00:21.00>po slovu
            """.trimIndent()
        assertTrue(Lrc.isSynced(text))
        assertEquals(
            listOf(4500L to "Refrén", 12000L to "První řádek", 19623L to "Slovo po slovu", 64700L to "Refrén"),
            Lrc.parse(text).map { it.timeMs to it.text },
        )
        assertEquals("Refrén\nPrvní řádek\nSlovo po slovu\nRefrén", Lrc.plain(text))
    }

    @Test
    fun plainText() {
        val text = "Bez časů\ndruhý řádek\n"
        assertFalse(Lrc.isSynced(text))
        assertEquals("Bez časů\ndruhý řádek", Lrc.plain(text))
    }
}
