/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlin.test.Test
import kotlin.test.assertEquals

class ExtensionMessagesTest {
    @Test
    fun logWithoutUrls() {
        assertEquals("Test: connection to … failed", withoutAddresses("Test: connection to https://api.example.net/v1?x=1 failed"))
        assertEquals("Test: UnknownHostException: …", withoutAddresses("Test: UnknownHostException: cdn.tv.example.cz"))
        assertEquals("Connection refused: …", withoutAddresses("Connection refused: 192.168.0.10:8080"))
        assertEquals(
            "Automatically updated from version 0.2.2 to 0.3.0",
            withoutAddresses("Automatically updated from version 0.2.2 to 0.3.0"),
        )
        assertEquals("Video on demand (detail): provider-error", withoutAddresses("Video on demand (detail): provider-error"))
    }
}
