/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AdminService
import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.domain.ServerInfo
import cz.klucon.lumaframe.server.extensions.Extension
import cz.klucon.lumaframe.server.extensions.ExtensionManifest
import cz.klucon.lumaframe.server.extensions.ExtensionPoint
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.SettingSpec
import cz.klucon.lumaframe.server.extensions.SettingType
import cz.klucon.lumaframe.server.platform.FolderBrowser
import cz.klucon.lumaframe.server.platform.PasswordHasher
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.AccountStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import cz.klucon.lumaframe.server.storage.UserAdminStore
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An add-on with a required API key for the add-on management test. */
private class KeyedExtension : Extension {
    override val manifest =
        ExtensionManifest(
            "keyed",
            "Keyed",
            "1.0",
            "Test",
            null,
            mapOf("cs" to "Test"),
            setOf(ExtensionPoint.METADATA),
            emptySet(),
            listOf("example.org"),
            listOf(SettingSpec("apiKey", SettingType.SECRET, required = true)),
        )
}

class AdminApiTest {
    private lateinit var db: Database
    private lateinit var auth: AuthService
    private lateinit var admin: AdminService

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        val hasher = PasswordHasher(memoryKib = 1024, iterations = 1)
        auth = AuthService(AccountStore(db.dataSource), hasher = hasher)
        admin = AdminService(UserAdminStore(db.dataSource), SetupStore(db.dataSource), auth, hasher)
        auth.createUser("ondrej", "Ondřej", "dlouheheslo", Role.ADMIN)
        auth.createUser("anna", "Anna", "annaheslo1", Role.USER)
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun ApplicationTestBuilder.app() {
        val env = SetupEnvironment(8095, "0.0.0.0", null, FolderBrowser(emptyList()) { "" })
        application {
            lumaframeApi(
                ServerInfo("Test", "0", "id"),
                auth = auth,
                admin = admin to AdminContext(ServerInfo("Test", "0", "id"), env, emptyList()) { true },
                extensions =
                    ExtensionRegistry(
                        listOf(KeyedExtension()),
                        ExtensionStore(db.dataSource),
                        SecretBox.openOrCreate(createTempDirectory("lumaframe-admin")),
                        "test",
                    ),
            )
        }
    }

    /** Signs in and returns (cookie, csrf). */
    private suspend fun HttpClient.signIn(
        user: String,
        password: String,
    ): Pair<String, String> {
        val r =
            post("/api/v1/auth/login") {
                contentType(ContentType.Application.Json)
                setBody("""{"username":"$user","password":"$password"}""")
            }
        val cookie =
            r.headers
                .getAll(HttpHeaders.SetCookie)!!
                .first { it.startsWith(SESSION_COOKIE) }
                .substringBefore(';')
        val csrf = Regex("\"csrfToken\":\"([^\"]+)\"").find(r.bodyAsText())!!.groupValues[1]
        return cookie to csrf
    }

    @Test
    fun administrationOnlyForAdmins() =
        testApplication {
            app()
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/admin/users").status)
            val (annaCookie, _) = client.signIn("anna", "annaheslo1")
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/admin/users") { header(HttpHeaders.Cookie, annaCookie) }.status)
            val (cookie, csrf) = client.signIn("ondrej", "dlouheheslo")
            val list = client.get("/api/v1/admin/users") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, list.status)
            assertTrue("\"anna\"" in list.bodyAsText())
            val overview = client.get("/api/v1/admin/overview") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertTrue("\"users\":2" in overview, overview)
            // a change without CSRF is rejected, with CSRF it passes
            val noCsrf =
                client.post("/api/v1/admin/users") {
                    header(HttpHeaders.Cookie, cookie)
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"petr","password":"petrheslo1"}""")
                }
            assertEquals(HttpStatusCode.Forbidden, noCsrf.status)
            val created =
                client.post("/api/v1/admin/users") {
                    header(HttpHeaders.Cookie, cookie)
                    header(CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"petr","password":"petrheslo1","role":"user"}""")
                }
            assertEquals(HttpStatusCode.Created, created.status)
        }

    @Test
    fun adminCannotRemoveOwnRole() =
        testApplication {
            app()
            val (cookie, csrf) = client.signIn("ondrej", "dlouheheslo")
            val me =
                admin
                    .listUsers()
                    .first { it.user.username == "ondrej" }
                    .user.id
            val r =
                client.patch("/api/v1/admin/users/$me") {
                    header(HttpHeaders.Cookie, cookie)
                    header(CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody("""{"role":"user"}""")
                }
            assertEquals(HttpStatusCode.Conflict, r.status)
            assertTrue("self-lockout" in r.bodyAsText(), "own account; last administrator see AdminServiceTest")
        }

    @Test
    fun ownPasswordChangeByRegularUser() =
        testApplication {
            app()
            val (cookie, csrf) = client.signIn("anna", "annaheslo1")
            val wrong =
                client.post("/api/v1/me/password") {
                    header(HttpHeaders.Cookie, cookie)
                    header(CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody("""{"current":"spatne","new":"noveheslo1"}""")
                }
            assertEquals(HttpStatusCode.Forbidden, wrong.status)
            val ok =
                client.post("/api/v1/me/password") {
                    header(HttpHeaders.Cookie, cookie)
                    header(CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody("""{"current":"annaheslo1","new":"noveheslo1"}""")
                }
            assertEquals(HttpStatusCode.NoContent, ok.status)
            assertEquals(
                HttpStatusCode.OK,
                client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, cookie) }.status,
                "stays signed in",
            )
        }

    @Test
    fun deviceSignInAndRecord() =
        testApplication {
            app()
            val (annaCookie, _) = client.signIn("anna", "annaheslo1")
            client.post("/api/v1/auth/login") {
                contentType(ContentType.Application.Json)
                setBody("""{"username":"anna","password":"spatne"}""")
            }
            val (cookie, csrf) = client.signIn("ondrej", "dlouheheslo")
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/admin/sessions") { header(HttpHeaders.Cookie, annaCookie) }.status)
            val sessions = client.get("/api/v1/admin/sessions") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertFalse(cookie.substringAfter('=') in sessions, "the token must not be issued")
            val annaId = Regex("\"id\":\"([0-9a-f]+)\",\"username\":\"anna\"").find(sessions)!!.groupValues[1]
            assertTrue(Regex("\"username\":\"ondrej\"[^}]*\"current\":true").containsMatchIn(sessions), sessions)
            // revoking requires CSRF; after revoking Anna is signed out
            assertEquals(
                HttpStatusCode.Forbidden,
                client.delete("/api/v1/admin/sessions/$annaId") { header(HttpHeaders.Cookie, cookie) }.status,
            )
            val revoked =
                client.delete("/api/v1/admin/sessions/$annaId") {
                    header(HttpHeaders.Cookie, cookie)
                    header(CSRF_HEADER, csrf)
                }
            assertEquals(HttpStatusCode.NoContent, revoked.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, annaCookie) }.status)
            val missing =
                client.delete("/api/v1/admin/sessions/zzz") {
                    header(HttpHeaders.Cookie, cookie)
                    header(CSRF_HEADER, csrf)
                }
            assertEquals(HttpStatusCode.NotFound, missing.status)
            val activity = client.get("/api/v1/admin/activity") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertTrue("\"success\":false" in activity && "\"success\":true" in activity, activity)
            val overview = client.get("/api/v1/admin/overview") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertTrue("\"uptimeSeconds\"" in overview && "\"disks\"" in overview, overview)
        }

    @Test
    fun appSignedInWithToken() =
        testApplication {
            app()
            val r =
                client.post("/api/v1/auth/token") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"anna","password":"annaheslo1","device":"Sony Android TV"}""")
                }
            assertEquals(HttpStatusCode.OK, r.status)
            assertTrue(r.headers.getAll(HttpHeaders.SetCookie).isNullOrEmpty(), "the token does not go into a cookie")
            val token = Regex("\"token\":\"([^\"]+)\"").find(r.bodyAsText())!!.groupValues[1]
            val me = client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer $token") }
            assertEquals(HttpStatusCode.OK, me.status)
            assertTrue("\"username\":\"anna\"" in me.bodyAsText())
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer neplatny") }.status,
            )
            // a modifying request with a token does not need CSRF, with a cookie it does
            val (cookie, _) = client.signIn("ondrej", "dlouheheslo")
            val sessions = client.get("/api/v1/admin/sessions") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertTrue("Sony Android TV" in sessions, "device in the sign-in overview")
            // after an update the app reports a more precise name – it replaces the one from sign-in
            client.get("/api/v1/auth/me") {
                header(HttpHeaders.Authorization, "Bearer $token")
                header(DEVICE_HEADER, "Android+TV+%C2%B7+H96_MAX_M5")
            }
            client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer $token") }
            val renamed = client.get("/api/v1/admin/sessions") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertTrue("Android TV · H96_MAX_M5" in renamed && "Sony Android TV" !in renamed, renamed)
            assertEquals(HttpStatusCode.Forbidden, client.post("/api/v1/auth/logout") { header(HttpHeaders.Cookie, cookie) }.status)
            assertEquals(
                HttpStatusCode.NoContent,
                client.post("/api/v1/auth/logout") { header(HttpHeaders.Authorization, "Bearer $token") }.status,
            )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer $token") }.status,
            )
        }

    @Test
    fun addonManagement() =
        testApplication {
            app()
            val (annaCookie, _) = client.signIn("anna", "annaheslo1")
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/admin/extensions") { header(HttpHeaders.Cookie, annaCookie) }.status)
            val (cookie, csrf) = client.signIn("ondrej", "dlouheheslo")
            val list = client.get("/api/v1/admin/extensions") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertTrue("\"id\":\"keyed\"" in list && "\"enabled\":false" in list, list)

            suspend fun patch(body: String) =
                client.patch("/api/v1/admin/extensions/keyed") {
                    header(HttpHeaders.Cookie, cookie)
                    header(CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            val missing = patch("""{"enabled":true}""")
            assertEquals(HttpStatusCode.UnprocessableEntity, missing.status)
            assertTrue("\"reason\":\"setting-required\"" in missing.bodyAsText(), missing.bodyAsText())
            val on = patch("""{"enabled":true,"settings":{"apiKey":"tajny-klic-123"}}""")
            assertEquals(HttpStatusCode.OK, on.status)
            val body = on.bodyAsText()
            assertTrue("\"enabled\":true" in body && "\"secretsSet\":[\"apiKey\"]" in body, body)
            assertFalse("tajny-klic-123" in body, "the API key is never returned")
            val events = client.get("/api/v1/admin/extensions/keyed/events") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertTrue("Enabled" in events, events)
            val test =
                client.post("/api/v1/admin/extensions/keyed/test") {
                    header(HttpHeaders.Cookie, cookie)
                    header(CSRF_HEADER, csrf)
                }
            assertTrue("\"ok\":true" in test.bodyAsText(), test.bodyAsText())
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/v1/admin/extensions/neni/events") { header(HttpHeaders.Cookie, cookie) }.status,
            )
        }
}
