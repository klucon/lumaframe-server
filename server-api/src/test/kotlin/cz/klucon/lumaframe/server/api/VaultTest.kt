/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.auth.VaultUnlock
import cz.klucon.lumaframe.server.auth.vaultAvailable
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.platform.PasswordHasher
import cz.klucon.lumaframe.server.storage.AccountStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ProfileStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #612: a vault library is hidden until the session unlocks it; the unlock belongs to one session only. */
class VaultTest {
    private lateinit var db: Database
    private lateinit var profiles: ProfileService
    private lateinit var setup: SetupStore
    private lateinit var tv: AuthenticatedSession
    private lateinit var phone: AuthenticatedSession

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        val hasher = PasswordHasher(memoryKib = 1024, iterations = 1)
        val auth = AuthService(AccountStore(db.dataSource), hasher = hasher)
        setup = SetupStore(db.dataSource)
        profiles = ProfileService(ProfileStore(db.dataSource), setup, auth, hasher)
        val user = auth.createUser("ondrej", "Ondřej", "dlouheheslo", Role.ADMIN)
        tv = AuthenticatedSession(user, "csrf-tv")
        phone = AuthenticatedSession(user, "csrf-phone")
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun vaultLibraryIsHiddenUntilUnlocked() {
        val films = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf("/media/filmy")).id
        val vault = setup.createLibrary("Soukromé", LibraryType.VIDEOS, listOf("/media/soukrome")).id
        setup.setVault(vault, true)
        assertEquals(listOf(films), profiles.visibleLibraries(tv).map { it.id }, "hidden, also without a PIN")
        assertFalse(profiles.vaultAvailable(tv), "no PIN = nothing to unlock")
        assertEquals(VaultUnlock.NO_PIN, profiles.vault.unlock(tv, "1234"))

        profiles.vault.setPin("2468")
        assertTrue(profiles.vaultAvailable(tv))
        assertEquals(VaultUnlock.WRONG_PIN, profiles.vault.unlock(tv, "1111"))
        assertEquals(VaultUnlock.OK, profiles.vault.unlock(tv, "2468"))
        assertEquals(listOf(films, vault), profiles.visibleLibraries(tv).map { it.id })
        assertEquals(listOf(films), profiles.visibleLibraries(phone).map { it.id }, "only the session that unlocked it")

        profiles.vault.lock(tv)
        assertEquals(listOf(films), profiles.visibleLibraries(tv).map { it.id })
        profiles.vault.unlock(tv, "2468")
        profiles.vault.setPin("1357")
        assertEquals(listOf(films), profiles.visibleLibraries(tv).map { it.id }, "a new PIN locks all sessions")
    }

    @Test
    fun fiveWrongPinsLockTheSessionOut() {
        val vault = setup.createLibrary("Soukromé", LibraryType.VIDEOS, listOf("/media/soukrome")).id
        setup.setVault(vault, true)
        profiles.vault.setPin("2468")
        repeat(5) { assertEquals(VaultUnlock.WRONG_PIN, profiles.vault.unlock(phone, "0000")) }
        assertEquals(VaultUnlock.TOO_MANY_ATTEMPTS, profiles.vault.unlock(phone, "2468"), "even the right PIN for five minutes")
        assertEquals(VaultUnlock.OK, profiles.vault.unlock(tv, "2468"), "another session is not affected")
    }
}
