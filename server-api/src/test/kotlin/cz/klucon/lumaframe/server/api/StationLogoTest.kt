/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StationLogoTest {
    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    @Test
    fun typeByFirstBytes() {
        assertEquals("image/png", StationLogo.type(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0)))
        assertEquals("image/jpeg", StationLogo.type(bytes(0xFF, 0xD8, 0xFF, 0xE0)))
        assertEquals("image/webp", StationLogo.type("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.US_ASCII)))
        assertNull(StationLogo.type("<svg onload=\"alert(1)\"/>".toByteArray()), "SVG is not accepted")
        assertNull(StationLogo.type("RIFF\u0000\u0000\u0000\u0000WAVE".toByteArray(Charsets.US_ASCII)))
        assertNull(StationLogo.type(ByteArray(0)))
    }
}
