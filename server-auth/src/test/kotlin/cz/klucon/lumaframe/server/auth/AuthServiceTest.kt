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
import cz.klucon.lumaframe.server.storage.UsernameTakenException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthServiceTest {
    private lateinit var db: Database
    private lateinit var auth: AuthService

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        // Weaker Argon2 parameters only to keep the tests fast.
        auth = AuthService(AccountStore(db.dataSource), hasher = PasswordHasher(memoryKib = 1024, iterations = 1))
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun accountCreationAndRuleChecks() {
        assertFalse(auth.hasAnyUser())
        val admin = auth.createUser(" Ondřej ", "", "dlouheheslo", Role.ADMIN)
        assertEquals("Ondřej", admin.username)
        assertEquals("Ondřej", admin.displayName, "without a display name the username is used")
        assertTrue(auth.hasAnyUser())
        assertFailsWith<UsernameTakenException> { auth.createUser("ONDŘEJ", "x", "dlouheheslo", Role.USER) }
        assertFailsWith<InvalidAccountException> { auth.createUser("anna", "Anna", "kratke", Role.USER) }
        assertFailsWith<InvalidAccountException> { auth.createUser("a b", "A", "dlouheheslo", Role.USER) }
    }

    @Test
    fun signInSessionAndSignOut() {
        auth.createUser("anna", "Anna", "spravneheslo", Role.USER)
        val ok = assertIs<LoginResult.Success>(auth.login("ANNA", "spravneheslo", "192.168.0.10", "test"))
        val session = assertNotNull(auth.session(ok.token))
        assertEquals("anna", session.user.username)
        assertEquals(ok.csrfToken, session.csrfToken)
        // the database holds only the token hash, never the token itself
        db.dataSource.connection.use { c ->
            c.createStatement().executeQuery("SELECT token_hash FROM user_session").use { rs ->
                rs.next()
                assertFalse(rs.getString(1) == ok.token)
            }
        }
        auth.logout(ok.token)
        assertNull(auth.session(ok.token))
    }

    @Test
    fun wrongPasswordAndUnknownAccountLookTheSame() {
        auth.createUser("anna", "Anna", "spravneheslo", Role.USER)
        assertEquals(LoginResult.InvalidCredentials, auth.login("anna", "spatne", "10.0.0.1", null))
        assertEquals(LoginResult.InvalidCredentials, auth.login("nikdo", "cokoli", "10.0.0.1", null))
        assertNull(auth.session("vymysleny-token"))
    }

    @Test
    fun attemptLimitByName() {
        auth.createUser("anna", "Anna", "spravneheslo", Role.USER)
        repeat(5) { auth.login("anna", "spatne$it", "10.0.0.${it + 1}", null) }
        // even with the right password and from another IP the account is temporarily blocked
        assertIs<LoginResult.TooManyAttempts>(auth.login("anna", "spravneheslo", "10.0.0.99", null))
        // another account is not blocked
        auth.createUser("petr", "Petr", "petrovoheslo", Role.USER)
        assertIs<LoginResult.Success>(auth.login("petr", "petrovoheslo", "10.0.0.99", null))
    }

    @Test
    fun spacesInNameDoNotBypassLimit() {
        auth.createUser("anna", "Anna", "spravneheslo", Role.USER)
        listOf("anna", " anna", "anna ", "  anna", "anna  ").forEachIndexed { i, name ->
            auth.login(name, "spatne$i", "10.0.1.${i + 1}", null)
        }
        assertIs<LoginResult.TooManyAttempts>(auth.login("anna", "spravneheslo", "10.0.1.99", null))
    }

    @Test
    fun signInDoesNotFillInternalLimits() {
        val user = auth.createUser("anna", "Anna", "spravneheslo", Role.USER)
        repeat(5) { auth.login("#pin:${user.id}", "0000", "10.0.2.${it + 1}", null) }
        // the profile PIN from another IP stays verifiable – a stranger's sign-in attempts did not block it
        assertEquals(SetupCodeResult.OK, auth.limitedCheck("10.0.2.99", "#pin:${user.id}") { true })
    }

    @Test
    fun attemptLimitByIp() {
        repeat(20) { auth.login("neexistuje$it", "x", "203.0.113.5", null) }
        auth.createUser("anna", "Anna", "spravneheslo", Role.USER)
        assertIs<LoginResult.TooManyAttempts>(auth.login("anna", "spravneheslo", "203.0.113.5", null))
        assertIs<LoginResult.Success>(auth.login("anna", "spravneheslo", "192.168.0.10", null))
    }

    @Test
    fun disabledAccountCannotSignInEvenWithValidSession() {
        auth.createUser("anna", "Anna", "spravneheslo", Role.USER)
        val ok = assertIs<LoginResult.Success>(auth.login("anna", "spravneheslo", "192.168.0.10", null))
        db.dataSource.connection.use { it.createStatement().execute("UPDATE user_account SET disabled = true") }
        assertNull(auth.session(ok.token), "disabling the account also ends running sessions")
        assertEquals(LoginResult.InvalidCredentials, auth.login("anna", "spravneheslo", "192.168.0.10", null))
    }
}
