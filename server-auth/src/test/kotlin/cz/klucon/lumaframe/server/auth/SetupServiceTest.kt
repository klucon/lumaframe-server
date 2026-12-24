/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.platform.PasswordHasher
import cz.klucon.lumaframe.server.platform.SetupCode
import cz.klucon.lumaframe.server.storage.AccountStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.LibraryConflictException
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SetupServiceTest {
    private lateinit var db: Database
    private lateinit var auth: AuthService
    private lateinit var setup: SetupService
    private val media: Path = createTempDirectory("lumaframe-setup-test")
    private val filmy: Path = Files.createDirectory(media.resolve("filmy"))
    private val deti: Path = Files.createDirectory(media.resolve("deti"))

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        lateinit var s: SetupService
        auth =
            AuthService(
                AccountStore(db.dataSource),
                hasher = PasswordHasher(memoryKib = 1024, iterations = 1),
                setupCompleted = { s.isCompleted() },
            )
        s = SetupService(SetupStore(db.dataSource), auth)
        setup = s
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
        media.toFile().deleteRecursively() // only the test's own temporary folder
    }

    @Test
    fun fullWizardFlow() {
        assertEquals(SetupStatus(completed = false, hasAdmin = false, language = "en"), setup.status())
        setup.setLanguage("en")
        val admin = setup.createAdmin("ondrej", "Ondřej", "dlouheheslo", "192.168.0.10", null)
        assertEquals(Role.ADMIN, admin.user.role)
        assertTrue(auth.session(admin.token) != null, "the administrator is signed in right after creation")
        val lib = setup.addLibrary(" Děti ", "mixed", listOf("$deti/", deti.toString()))
        assertEquals("Děti", lib.name)
        assertEquals(LibraryType.MIXED, lib.type)
        assertEquals(listOf(deti.toString()), lib.folders, "the path is normalised and the duplicate removed")
        setup.complete()
        assertEquals(SetupStatus(completed = true, hasAdmin = true, language = "en"), setup.status())
        assertFailsWith<SetupClosedException> { setup.addLibrary("Filmy", "movies", listOf(filmy.toString())) }
        assertFailsWith<SetupClosedException> { setup.createAdmin("druhy", "", "dlouheheslo", "1.1.1.1", null) }
        assertFailsWith<SetupClosedException> { setup.setLanguage("cs") }
    }

    @Test
    fun twoBrowsersDoNotCreateTwoAdmins() {
        val pool = Executors.newFixedThreadPool(2)
        val results =
            (1..2)
                .map { i ->
                    pool.submit(Callable { runCatching { setup.createAdmin("admin$i", "", "dlouheheslo", "10.0.0.$i", null) } })
                }.map { it.get() }
        pool.shutdown()
        assertEquals(1, results.count { it.isSuccess }, "exactly one administrator")
        assertIs<SetupClosedException>(results.first { it.isFailure }.exceptionOrNull())
        db.dataSource.connection.use { c ->
            c.createStatement().executeQuery("SELECT count(*) FROM user_account").use {
                it.next()
                assertEquals(1, it.getInt(1))
            }
        }
    }

    @Test
    fun libraryChecks() {
        setup.createAdmin("ondrej", "", "dlouheheslo", "10.0.0.1", null)
        assertFailsWith<InvalidLibraryException> { setup.addLibrary("X", "kazety", listOf(filmy.toString())) }
        assertFailsWith<InvalidLibraryException> { setup.addLibrary("X", "movies", listOf("media/filmy")) }
        assertFailsWith<InvalidLibraryException> { setup.addLibrary("X", "movies", listOf(media.resolve("neexistuje").toString())) }
        assertFailsWith<InvalidLibraryException> { setup.addLibrary("X", "movies", emptyList()) }
        assertFailsWith<InvalidLibraryException> { setup.addLibrary("  ", "movies", listOf(filmy.toString())) }
        setup.addLibrary("Filmy", "movies", listOf(filmy.toString()))
        assertFailsWith<LibraryConflictException> { setup.addLibrary("FILMY", "movies", listOf(deti.toString())) }
        assertFailsWith<LibraryConflictException> { setup.addLibrary("Jiné", "videos", listOf(filmy.toString())) }
        assertEquals(1, setup.libraries().size, "failed attempts created nothing")
    }

    @Test
    fun beforeCompletionOnlyAdminSignsIn() {
        setup.createAdmin("ondrej", "", "dlouheheslo", "10.0.0.1", null)
        auth.createUser("anna", "Anna", "annaheslo1", Role.USER)
        assertEquals(LoginResult.InvalidCredentials, auth.login("anna", "annaheslo1", "10.0.0.2", null))
        assertIs<LoginResult.Success>(auth.login("ondrej", "dlouheheslo", "10.0.0.2", null))
        setup.complete()
        assertIs<LoginResult.Success>(auth.login("anna", "annaheslo1", "10.0.0.2", null))
    }

    @Test
    fun setupCodeIsRequiredAndAttemptsLimited() {
        val code = SetupCode.openOrCreate(media)
        val guarded = SetupService(SetupStore(db.dataSource), auth, code)
        assertFailsWith<InvalidSetupCodeException> { guarded.createAdmin("ondrej", "", "dlouheheslo", "10.0.0.1", null, "SPATNY") }
        repeat(4) { runCatching { guarded.createAdmin("ondrej", "", "dlouheheslo", "10.0.0.${it + 2}", null, "X$it") } }
        val blocked =
            assertFailsWith<InvalidSetupCodeException> { guarded.createAdmin("ondrej", "", "dlouheheslo", "10.0.0.9", null, code.value) }
        assertTrue(blocked.tooManyAttempts, "after 5 wrong codes the wizard is temporarily blocked even for the right code")
        assertFalse(setup.status().hasAdmin)
    }

    @Test
    fun correctSetupCodeCaseInsensitive() {
        val code = SetupCode.openOrCreate(media)
        val guarded = SetupService(SetupStore(db.dataSource), auth, code)
        val admin = guarded.createAdmin("ondrej", "", "dlouheheslo", "10.0.0.1", null, " ${code.value.lowercase()} ")
        assertEquals(Role.ADMIN, admin.user.role)
        assertEquals(
            "rw-------",
            java.nio.file.attribute.PosixFilePermissions
                .toString(Files.getPosixFilePermissions(media.resolve(SetupCode.FILE))),
        )
    }

    @Test
    fun libraryRemoval() {
        setup.createAdmin("ondrej", "", "dlouheheslo", "10.0.0.1", null)
        val lib = setup.addLibrary("Filmy", "movies", listOf(filmy.toString()))
        assertTrue(setup.removeLibrary(lib.id))
        assertFalse(setup.removeLibrary(lib.id), "the second time it no longer exists")
        assertTrue(Files.isDirectory(filmy), "the files on disk stay")
        setup.addLibrary("Filmy", "movies", listOf(filmy.toString()))
        setup.complete()
        assertFailsWith<SetupClosedException> { setup.removeLibrary(1) }
    }

    @Test
    fun unsupportedLanguage() {
        assertFailsWith<InvalidLibraryException> { setup.setLanguage("de") }
        assertFalse(setup.status().completed)
    }
}
