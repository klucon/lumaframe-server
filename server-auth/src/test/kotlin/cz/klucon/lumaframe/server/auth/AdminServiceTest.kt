/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.platform.PasswordHasher
import cz.klucon.lumaframe.server.storage.AccountStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.LastAdminException
import cz.klucon.lumaframe.server.storage.LibraryConflictException
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import cz.klucon.lumaframe.server.storage.UserAdminStore
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdminServiceTest {
    private lateinit var db: Database
    private lateinit var auth: AuthService
    private lateinit var admin: AdminService
    private val hasher = PasswordHasher(memoryKib = 1024, iterations = 1)
    private val media: Path = createTempDirectory("lumaframe-admin-test")
    private val filmy: Path = Files.createDirectory(media.resolve("filmy"))
    private val serialy: Path = Files.createDirectory(media.resolve("serialy"))

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        auth = AuthService(AccountStore(db.dataSource), hasher = hasher)
        admin = AdminService(UserAdminStore(db.dataSource), SetupStore(db.dataSource), auth, hasher)
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
        media.toFile().deleteRecursively() // only the test's own temporary folder
    }

    private fun login(
        name: String,
        password: String,
    ) = assertIs<LoginResult.Success>(auth.login(name, password, "10.0.0.1", null))

    @Test
    fun lastAdminRemains() {
        val boss = auth.createUser("ondrej", "", "dlouheheslo", Role.ADMIN)
        assertFailsWith<LastAdminException> { admin.updateUser(boss.id, null, Role.USER, null) }
        assertFailsWith<LastAdminException> { admin.updateUser(boss.id, null, null, true) }
        assertFailsWith<LastAdminException> { admin.deleteUser(boss.id) }
        assertEquals(
            Role.ADMIN,
            admin
                .listUsers()
                .single()
                .user.role,
            "the failed change was rolled back",
        )
        val second = auth.createUser("anna", "", "dlouheheslo", Role.ADMIN)
        assertTrue(admin.deleteUser(boss.id), "with a second administrator deleting works")
        assertFailsWith<LastAdminException> { admin.updateUser(second.id, null, Role.USER, null) }
    }

    @Test
    fun adminCannotDisableOwnAccount() {
        val boss = auth.createUser("ondrej", "", "dlouheheslo", Role.ADMIN)
        val second = auth.createUser("anna", "", "dlouheheslo", Role.ADMIN)
        assertFailsWith<SelfLockoutException> { admin.updateUser(boss.id, null, null, true, actorId = boss.id) }
        assertFailsWith<SelfLockoutException> { admin.updateUser(boss.id, null, Role.USER, null, actorId = boss.id) }
        assertFailsWith<SelfLockoutException> { admin.deleteUser(boss.id, actorId = boss.id) }
        assertEquals("Šéf", admin.updateUser(boss.id, "Šéf", Role.ADMIN, false, actorId = boss.id)?.displayName, "own name")
        assertEquals(true, admin.updateUser(second.id, null, null, true, actorId = boss.id)?.disabled, "may disable another administrator")
    }

    @Test
    fun disablingAndNewPasswordEndSignIn() {
        auth.createUser("ondrej", "", "dlouheheslo", Role.ADMIN)
        val anna = auth.createUser("anna", "Anna", "annaheslo1", Role.USER)
        val s1 = login("anna", "annaheslo1")
        admin.updateUser(anna.id, null, null, true)
        assertNull(auth.session(s1.token))
        admin.updateUser(anna.id, " Anna Nová ", null, false)
        val s2 = login("anna", "annaheslo1")
        assertTrue(admin.resetPassword(anna.id, "noveheslo1"))
        assertNull(auth.session(s2.token), "a new password from the administrator ends the session")
        login("anna", "noveheslo1")
        assertEquals(
            "Anna Nová",
            admin
                .listUsers()
                .first { it.user.id == anna.id }
                .user.displayName,
        )
        assertFailsWith<InvalidAccountException> { admin.resetPassword(anna.id, "kratke") }
    }

    @Test
    fun ownPasswordChange() {
        val me = auth.createUser("ondrej", "", "dlouheheslo", Role.ADMIN)
        val here = login("ondrej", "dlouheheslo")
        val elsewhere = login("ondrej", "dlouheheslo")
        assertFailsWith<WrongPasswordException> { admin.changeOwnPassword(me.id, "spatne", "noveheslo1", here.token) }
        admin.changeOwnPassword(me.id, "dlouheheslo", "noveheslo1", here.token)
        assertNotNull(auth.session(here.token), "the current session stays")
        assertNull(auth.session(elsewhere.token), "the other devices are signed out")
        login("ondrej", "noveheslo1")
    }

    @Test
    fun libraryEdit() {
        val lib = admin.libraries.add("Seriály", "movies", listOf(serialy.toString()))
        val fixed = assertNotNull(admin.libraries.update(lib.id, null, "shows", null))
        assertEquals(LibraryType.SHOWS, fixed.type)
        assertEquals(listOf(serialy.toString()), fixed.folders, "folders unchanged")
        val moved = assertNotNull(admin.libraries.update(lib.id, "Seriály a filmy", null, listOf(serialy.toString(), filmy.toString())))
        assertEquals(listOf(filmy.toString(), serialy.toString()), moved.folders)
        admin.libraries.add("Filmy", "movies", listOf(Files.createDirectory(media.resolve("dalsi")).toString()))
        assertFailsWith<LibraryConflictException> { admin.libraries.update(lib.id, "FILMY", null, null) }
        assertFailsWith<InvalidLibraryException> { admin.libraries.update(lib.id, null, "kazety", null) }
        assertNull(admin.libraries.update(9999, "X", null, null))
    }
}
