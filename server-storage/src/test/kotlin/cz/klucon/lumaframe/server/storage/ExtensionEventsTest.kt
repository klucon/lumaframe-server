/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlin.test.Test
import kotlin.test.assertEquals

class ExtensionEventsTest {
    @Test
    fun logDeletionOfOneAddonOnly() =
        TestDatabase.fresh().use { db ->
            val store = ExtensionStore(db.dataSource)
            store.event("oneplay", "error", EventText.plain("Live TV (stream): provider-error"))
            store.event("oneplay", "info", EventText.of("addon.test-ok", "Test: OK"))
            store.event("primaplus", "error", EventText.plain("Video on demand (search): provider-error"))
            assertEquals(2, store.clearEvents("oneplay"))
            assertEquals(0, store.events("oneplay", 50).size)
            assertEquals(1, store.events("primaplus", 50).size, "another add-on's log stays")
            assertEquals(setOf("primaplus"), store.lastErrors().keys)
        }
}
