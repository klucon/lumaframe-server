/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.client

import cz.klucon.lumaframe.server.api.AdminContext
import cz.klucon.lumaframe.server.api.SetupEnvironment
import cz.klucon.lumaframe.server.api.lumaframeApi
import cz.klucon.lumaframe.server.auth.AdminService
import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.client.apis.AuthApi
import cz.klucon.lumaframe.server.client.apis.LibrariesApi
import cz.klucon.lumaframe.server.client.apis.ProfilesApi
import cz.klucon.lumaframe.server.client.apis.SystemApi
import cz.klucon.lumaframe.server.client.infrastructure.ApiClient
import cz.klucon.lumaframe.server.client.infrastructure.ClientException
import cz.klucon.lumaframe.server.client.models.AccessDto
import cz.klucon.lumaframe.server.client.models.LoginRequest
import cz.klucon.lumaframe.server.client.models.ProfileCreateRequest
import cz.klucon.lumaframe.server.client.models.SwitchRequest
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.domain.ServerInfo
import cz.klucon.lumaframe.server.platform.FolderBrowser
import cz.klucon.lumaframe.server.platform.PasswordHasher
import cz.klucon.lumaframe.server.storage.AccountStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ProfileStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import cz.klucon.lumaframe.server.storage.UserAdminStore
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The generated client against a real server (Netty on a free port): verifies that the contract also holds "on the
 * wire" – sign-in with a session cookie, CSRF token, profiles and filtered libraries.
 */
class GeneratedClientTest {
    private lateinit var db: Database
    private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private lateinit var base: String

    /** The simplest cookie store (one session). */
    private val http =
        OkHttpClient
            .Builder()
            .cookieJar(
                object : CookieJar {
                    private val cookies = mutableListOf<Cookie>()

                    override fun saveFromResponse(
                        url: HttpUrl,
                        cookies: List<Cookie>,
                    ) {
                        this.cookies.removeAll { c -> cookies.any { it.name == c.name } }
                        this.cookies += cookies.filter { it.value.isNotEmpty() }
                    }

                    override fun loadForRequest(url: HttpUrl): List<Cookie> = cookies.toList()
                },
            ).build()

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        val hasher = PasswordHasher(memoryKib = 1024, iterations = 1)
        val auth = AuthService(AccountStore(db.dataSource), hasher = hasher)
        val setupStore = SetupStore(db.dataSource)
        val admin = AdminService(UserAdminStore(db.dataSource), setupStore, auth, hasher)
        val profiles = ProfileService(ProfileStore(db.dataSource), setupStore, auth, hasher)
        auth.createUser("ondrej", "Ondřej", "dlouheheslo", Role.ADMIN)
        setupStore.createLibrary("Filmy", LibraryType.MOVIES, listOf("/media/filmy"))
        setupStore.createLibrary("Děti", LibraryType.MIXED, listOf("/media/deti"))
        val env = SetupEnvironment(0, "127.0.0.1", null, FolderBrowser(emptyList()) { "" })
        val info = ServerInfo("Test", "0.1.0-test", "id")
        server =
            embeddedServer(Netty, port = 0, host = "127.0.0.1") {
                lumaframeApi(info, auth = auth, admin = admin to AdminContext(info, env, emptyList()) { true }, profiles = profiles)
            }.start(wait = false)
        val port =
            runBlocking {
                server.engine
                    .resolvedConnectors()
                    .first()
                    .port
            }
        base = "http://127.0.0.1:$port"
        ApiClient.apiKey.remove("X-CSRF-Token")
    }

    @AfterTest
    fun tearDown() {
        if (::server.isInitialized) server.stop(0, 0)
        if (::db.isInitialized) db.close()
        ApiClient.apiKey.remove("X-CSRF-Token")
    }

    @Test
    fun signInProfilesAndLibraries() {
        assertEquals("0.1.0-test", SystemApi(base, http).getSystemInfo().version)
        val session = AuthApi(base, http).postAuthLogin(LoginRequest("ondrej", "dlouheheslo"))
        assertEquals("Ondřej", session.user.displayName)
        assertNull(session.profileId)
        ApiClient.apiKey["X-CSRF-Token"] = session.csrfToken

        val libraries = LibrariesApi(base, http).getLibraries()
        assertEquals(listOf("Děti", "Filmy"), libraries.map { it.name }.sorted())
        val kids = libraries.first { it.name == "Děti" }.id

        val profiles = ProfilesApi(base, http)
        val profile = profiles.postMeProfiles(ProfileCreateRequest("Děti", "1234", AccessDto(false, listOf(kids))))
        assertEquals(true, profile.hasPin)
        profiles.postMeProfile(SwitchRequest(profile.id, "1234")) // a profile with a PIN only with the PIN
        assertEquals(listOf("Děti"), LibrariesApi(base, http).getLibraries().map { it.name })
        assertEquals("Děti", AuthApi(base, http).getAuthMe().profileName)

        // a server error (RFC 9457) surfaces in the client as a ClientException with the status code
        val denied = assertFailsWith<ClientException> { profiles.postMeProfiles(ProfileCreateRequest("Other")) }
        assertEquals(403, denied.statusCode)
    }
}
