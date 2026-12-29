/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import cz.klucon.lumaframe.server.domain.Role
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Device capabilities kept with the session. */
class DeviceStoreTest {
    private lateinit var db: Database

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun declaredAndReported() {
        val accounts = AccountStore(db.dataSource)
        val user = accounts.createUser("jana", "Jana", "x", Role.USER)
        val hash = "a".repeat(64)
        accounts.createSession(hash, user.id, "csrf", Instant.now().plus(Duration.ofDays(1)), null, null)
        val devices = DeviceStore(db.dataSource)

        assertNull(devices.get(hash)!!.declared)
        assertTrue(devices.all().isEmpty(), "sessions without capabilities are not listed")
        assertEquals(1, devices.declare(hash, """{"videoCodecs": ["h264"]}"""))
        assertEquals(0, devices.declare(hash, """{"videoCodecs":["h264"]}"""), "unchanged capabilities are not written again")
        assertTrue(devices.report(hash, """{"name": "H96", "tests": [{"test": "video:hevc", "ok": false}]}"""))
        assertFalse(devices.report("b".repeat(64), "{}"), "an unknown session")

        val info = devices.all().getValue(hash.take(UserAdminStore.SESSION_ID_LENGTH))
        assertEquals("""{"videoCodecs": ["h264"]}""", info.declared)
        assertTrue(info.report!!.contains("H96"))
        assertNotNull(info.reportAt)
    }
}
