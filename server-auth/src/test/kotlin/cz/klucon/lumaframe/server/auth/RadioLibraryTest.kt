/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The Radio library created with the first radio add-on (big test 28. 12.). */
class RadioLibraryTest {
    private lateinit var db: Database
    private lateinit var store: SetupStore

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        store = SetupStore(db.dataSource)
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun createdOnceWithTheServerLanguage() {
        store.setSetting("server.language", "cs")
        store.createLibrary("rádio", LibraryType.MOVIES, listOf("/m"))
        val radio = RadioLibrary(store).ensure()
        assertEquals(LibraryType.RADIO to "Rádio 2", radio.type to radio.name, "a taken name gets a number")
        assertEquals(radio.id, RadioLibrary(store).ensure().id, "only one Radio library")
        assertEquals(2, store.libraries().size)
    }

    @Test
    fun englishByDefault() {
        assertEquals("Radio", RadioLibrary(store).ensure().name)
    }
}
