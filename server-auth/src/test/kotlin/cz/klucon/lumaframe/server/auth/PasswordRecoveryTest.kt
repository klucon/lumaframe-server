/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.platform.PasswordHasher
import cz.klucon.lumaframe.server.storage.AccountStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.TestDatabase
import cz.klucon.lumaframe.server.storage.UserAdminStore
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PasswordRecoveryTest {
    private lateinit var db: Database
    private lateinit var auth: AuthService
    private lateinit var users: UserAdminStore
    private lateinit var recovery: PasswordRecovery
    private val hasher = PasswordHasher(memoryKib = 1024, iterations = 1)

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        val accounts = AccountStore(db.dataSource)
        auth = AuthService(accounts, hasher = hasher)
        users = UserAdminStore(db.dataSource)
        recovery = PasswordRecovery(users, accounts, hasher)
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun newPasswordWorksAndOldNoLonger() {
        auth.createUser("jan", "Jan", "zapomenuteheslo", Role.ADMIN)
        val session = assertIs<LoginResult.Success>(auth.login("jan", "zapomenuteheslo", "10.0.0.1", null))
        val reset = assertIs<PasswordRecovery.Result.Reset>(recovery.reset("JAN"))
        assertEquals(16, reset.password.length)
        assertFalse(reset.wasDisabled)
        assertIs<LoginResult.InvalidCredentials>(auth.login("jan", "zapomenuteheslo", "10.0.0.2", null))
        assertIs<LoginResult.Success>(auth.login("jan", reset.password, "10.0.0.2", null))
        assertNull(auth.session(session.token), "the old session is ended")
    }

    @Test
    fun blockedAndDisabledAccountUsableRightAway() {
        val jan = auth.createUser("jan", "Jan", "zapomenuteheslo", Role.ADMIN)
        auth.createUser("eva", "Eva", "evinoheslo1", Role.ADMIN)
        users.update(jan.id, null, null, true)
        repeat(5) { auth.login("jan", "spatne-heslo", "10.0.0.1", null) }
        assertIs<LoginResult.TooManyAttempts>(auth.login("jan", "zapomenuteheslo", "10.0.0.1", null))
        val reset = assertIs<PasswordRecovery.Result.Reset>(recovery.reset("jan"))
        assertTrue(reset.wasDisabled)
        assertIs<LoginResult.Success>(auth.login("jan", reset.password, "10.0.0.1", null))
    }

    @Test
    fun unknownAccount() {
        auth.createUser("jan", "Jan", "zapomenuteheslo", Role.ADMIN)
        assertIs<PasswordRecovery.Result.NotFound>(recovery.reset("petr"))
        assertEquals(listOf("jan"), recovery.usernames())
    }
}
