/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class BuiltinLogosTest {
    @Test
    fun builtInAddonLogos() {
        listOf("tmdb", "musicbrainz", "wikipedia", "lrclib").forEach { id ->
            val png = assertNotNull(BuiltinLogos.png(id), id)
            assertEquals(listOf(0x89, 0x50, 0x4E, 0x47), png.take(4).map { it.toInt() and 0xFF }, "$id je PNG")
        }
        assertNull(BuiltinLogos.png("oneplay"), "an isolated add-on has its logo in the package")
        assertNull(BuiltinLogos.png("../addon-keys/lumaframe-2026"), "add-on ID only")
    }
}
