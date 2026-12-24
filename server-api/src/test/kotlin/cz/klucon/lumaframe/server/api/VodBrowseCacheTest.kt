/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VodBrowseCacheTest {
    @Test
    fun freshImmediatelyStaleImmediatelyAndBackgroundRefresh() {
        var now = 0L
        var calls = 0
        val cache = VodBrowseCache(freshMillis = 1_000, clock = { now })
        val load = {
            calls++
            JsonPrimitive("v$calls")
        }
        assertEquals(JsonPrimitive("v1"), cache.get("oneplay", load))
        assertEquals(JsonPrimitive("v1"), cache.get("oneplay", load), "fresh from memory")
        assertEquals(1, calls)
        now = 2_000
        assertEquals(JsonPrimitive("v1"), cache.get("oneplay", load), "a stale one is returned right away")
        repeat(50) { if (calls < 2) Thread.sleep(20) }
        assertEquals(2, calls, "and refreshed in the background")
        assertEquals(JsonPrimitive("v2"), cache.get("oneplay", load))
        assertFailsWith<IllegalStateException> { cache.get("primaplus") { error("chyba") } }
        assertEquals(JsonPrimitive("v3"), cache.get("primaplus", load), "the error was not stored")
        assertEquals(JsonArray(emptyList()), cache.get("xtreamcodes") { JsonArray(emptyList()) })
        assertEquals(JsonPrimitive("v4"), cache.get("xtreamcodes", load), "the empty catalog was not stored")
    }
}
