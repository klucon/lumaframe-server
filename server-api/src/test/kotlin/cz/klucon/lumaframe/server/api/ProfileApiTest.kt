/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AdminService
import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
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
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProfileApiTest {
    private lateinit var db: Database
    private lateinit var auth: AuthService
    private lateinit var admin: AdminService
    private lateinit var profiles: ProfileService
    private var films = 0L
    private var kids = 0L

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        val hasher = PasswordHasher(memoryKib = 1024, iterations = 1)
        auth = AuthService(AccountStore(db.dataSource), hasher = hasher)
        val setupStore = SetupStore(db.dataSource)
        admin = AdminService(UserAdminStore(db.dataSource), setupStore, auth, hasher)
        profiles = ProfileService(ProfileStore(db.dataSource), setupStore, auth, hasher)
        auth.createUser("ondrej", "Ondřej", "dlouheheslo", Role.ADMIN)
        auth.createUser("anna", "Anna", "annaheslo1", Role.USER)
        films = setupStore.createLibrary("Filmy", LibraryType.MOVIES, listOf("/media/filmy")).id
        kids = setupStore.createLibrary("Děti", LibraryType.MIXED, listOf("/media/deti")).id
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
                profiles = profiles,
            )
        }
    }

    private class Client(
        val http: HttpClient,
        val cookie: String,
        val csrf: String,
    ) {
        suspend fun get(path: String) = http.get(path) { header(HttpHeaders.Cookie, cookie) }

        suspend fun send(
            method: String,
            path: String,
            json: String = "{}",
        ): HttpResponse {
            val build: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
                header(HttpHeaders.Cookie, cookie)
                header(CSRF_HEADER, csrf)
                contentType(ContentType.Application.Json)
                setBody(json)
            }
            return when (method) {
                "POST" -> http.post(path, build)
                "PATCH" -> http.patch(path, build)
                "PUT" -> http.put(path, build)
                else -> http.delete(path, build)
            }
        }
    }

    private suspend fun HttpClient.signIn(
        user: String,
        password: String,
    ): Client {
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
        return Client(this, cookie, Regex("\"csrfToken\":\"([^\"]+)\"").find(r.bodyAsText())!!.groupValues[1])
    }

    private fun idOf(body: String) = Regex("\"id\":(\\d+)").find(body)!!.groupValues[1].toLong()

    @Test
    fun profileIsRestrictedAndPinProtectsSwitching() =
        testApplication {
            app()
            val o = client.signIn("ondrej", "dlouheheslo")
            val created =
                o.send(
                    "POST",
                    "/api/v1/me/profiles",
                    """{"name":"Děti","pin":"1234","access":{"allLibraries":false,"libraryIds":[$kids]}}""",
                )
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val kidsProfile = idOf(created.bodyAsText())
            assertEquals(HttpStatusCode.Conflict, o.send("POST", "/api/v1/me/profiles", """{"name":"děti"}""").status)
            assertEquals(HttpStatusCode.UnprocessableEntity, o.send("POST", "/api/v1/me/profiles", """{"name":"X","pin":"12"}""").status)
            assertFalse("pin_hash" in o.get("/api/v1/me/profiles").bodyAsText())
            assertEquals(HttpStatusCode.NoContent, o.send("PUT", "/api/v1/me/pin", """{"pin":"9999"}""").status)
            // main profile with a PIN: confirmation even from the main profile only with the PIN
            assertEquals(HttpStatusCode.Forbidden, o.send("POST", "/api/v1/me/profile", """{"profileId":null}""").status)
            assertEquals(HttpStatusCode.NoContent, o.send("POST", "/api/v1/me/profile", """{"profileId":null,"pin":"9999"}""").status)

            // into a profile with a PIN only with the PIN – even from the main profile; the profile sees only its libraries
            assertEquals(HttpStatusCode.Forbidden, o.send("POST", "/api/v1/me/profile", """{"profileId":$kidsProfile}""").status)
            assertEquals(
                HttpStatusCode.NoContent,
                o.send("POST", "/api/v1/me/profile", """{"profileId":$kidsProfile,"pin":"1234"}""").status,
            )
            val libs = o.get("/api/v1/libraries").bodyAsText()
            assertTrue("Děti" in libs && "Filmy" !in libs, libs)
            assertTrue("\"profileName\":\"Děti\"" in o.get("/api/v1/auth/me").bodyAsText())

            // a restricted profile must not manage the server or the account, even if the account belongs to an administrator
            assertEquals(HttpStatusCode.Forbidden, o.get("/api/v1/admin/users").status)
            assertEquals(HttpStatusCode.Forbidden, o.send("POST", "/api/v1/me/profiles", """{"name":"Jiný"}""").status)
            assertEquals(
                HttpStatusCode.Forbidden,
                o.send("POST", "/api/v1/me/password", """{"current":"dlouheheslo","new":"novehesl0"}""").status,
            )
            assertEquals(HttpStatusCode.Forbidden, o.send("PUT", "/api/v1/me/pin", """{"pin":""}""").status)
            assertFalse("libraryIds" in o.get("/api/v1/me/profiles").bodyAsText(), "the profile does not see library settings")

            // back to the main profile only with the account PIN
            assertEquals(HttpStatusCode.Forbidden, o.send("POST", "/api/v1/me/profile", """{"profileId":null,"pin":"0000"}""").status)
            assertEquals(HttpStatusCode.NoContent, o.send("POST", "/api/v1/me/profile", """{"profileId":null,"pin":"9999"}""").status)
            assertEquals(HttpStatusCode.OK, o.get("/api/v1/admin/users").status)
        }

    @Test
    fun kidsProfileOnlySelectedLibrariesAndLeavingWithPin() =
        testApplication {
            app()
            val o = client.signIn("ondrej", "dlouheheslo")
            val guest = idOf(o.send("POST", "/api/v1/me/profiles", """{"name":"Host"}""").bodyAsText())
            val child = """{"name":"Děti","child":true,"access":{"allLibraries":false,"libraryIds":[$kids]}}"""
            assertTrue("child-needs-pin" in o.send("POST", "/api/v1/me/profiles", child).bodyAsText())
            o.send("PUT", "/api/v1/me/pin", """{"pin":"9999"}""")
            assertTrue("child-libraries" in o.send("POST", "/api/v1/me/profiles", """{"name":"Děti","child":true}""").bodyAsText())
            val id = idOf(o.send("POST", "/api/v1/me/profiles", child).bodyAsText())
            // while a kids profile exists, the PIN cannot be removed nor all libraries allowed to it
            assertTrue("child-keeps-pin" in o.send("PUT", "/api/v1/me/pin", """{"pin":""}""").bodyAsText())
            assertTrue("child-libraries" in o.send("PATCH", "/api/v1/me/profiles/$id", """{"access":{}}""").bodyAsText())

            assertEquals(HttpStatusCode.NoContent, o.send("POST", "/api/v1/me/profile", """{"profileId":$id}""").status)
            assertTrue("\"child\":true" in o.get("/api/v1/auth/me").bodyAsText())
            val libs = o.get("/api/v1/libraries").bodyAsText()
            assertTrue("Děti" in libs && "Filmy" !in libs, libs)
            // not even a profile without a PIN is a way out; the client therefore gets it as a profile with a PIN
            assertTrue("\"name\":\"Host\",\"hasPin\":true" in o.get("/api/v1/me/profiles").bodyAsText())
            assertEquals(HttpStatusCode.Forbidden, o.send("POST", "/api/v1/me/profile", """{"profileId":$guest}""").status)
            assertEquals(HttpStatusCode.NoContent, o.send("POST", "/api/v1/me/profile", """{"profileId":$guest,"pin":"9999"}""").status)
            // from a regular profile back to the kids one without a PIN
            assertEquals(HttpStatusCode.NoContent, o.send("POST", "/api/v1/me/profile", """{"profileId":$id}""").status)
        }

    @Test
    fun repeatedWrongPinIsBlocked() =
        testApplication {
            app()
            val o = client.signIn("ondrej", "dlouheheslo")
            val p = idOf(o.send("POST", "/api/v1/me/profiles", """{"name":"Host"}""").bodyAsText())
            o.send("PUT", "/api/v1/me/pin", """{"pin":"9999"}""")
            o.send("POST", "/api/v1/me/profile", """{"profileId":$p}""")
            repeat(5) { assertEquals(HttpStatusCode.Forbidden, o.send("POST", "/api/v1/me/profile", """{"pin":"0000"}""").status) }
            assertEquals(HttpStatusCode.TooManyRequests, o.send("POST", "/api/v1/me/profile", """{"pin":"9999"}""").status)
        }

    @Test
    fun accountAndProfileLibraryAccess() =
        testApplication {
            app()
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/libraries").status)
            val o = client.signIn("ondrej", "dlouheheslo")
            val annaId = Regex("\"id\":(\\d+),\"username\":\"anna\"").find(o.get("/api/v1/admin/users").bodyAsText())!!.groupValues[1]
            val set = o.send("PUT", "/api/v1/admin/users/$annaId/libraries", """{"allLibraries":false,"libraryIds":[$films]}""")
            assertEquals(HttpStatusCode.NoContent, set.status)
            assertTrue("\"allLibraries\":false" in o.get("/api/v1/admin/users/$annaId/libraries").bodyAsText())

            val a = client.signIn("anna", "annaheslo1")
            val libs = a.get("/api/v1/libraries").bodyAsText()
            assertTrue("Filmy" in libs && "Děti" !in libs, libs)
            // a profile must not get a library the account does not have
            val denied = a.send("POST", "/api/v1/me/profiles", """{"name":"P","access":{"allLibraries":false,"libraryIds":[$kids]}}""")
            assertEquals(HttpStatusCode.UnprocessableEntity, denied.status)
            // "all" for a profile = all libraries of the account
            val p = idOf(a.send("POST", "/api/v1/me/profiles", """{"name":"P"}""").bodyAsText())
            a.send("POST", "/api/v1/me/profile", """{"profileId":$p}""")
            val inProfile = a.get("/api/v1/libraries").bodyAsText()
            assertTrue("Filmy" in inProfile && "Děti" !in inProfile, inProfile)
            assertEquals(HttpStatusCode.Forbidden, a.get("/api/v1/admin/users").status)
        }

    @Test
    fun profileDeletionEndsItsSessions() =
        testApplication {
            app()
            val owner = client.signIn("anna", "annaheslo1")
            val p = idOf(owner.send("POST", "/api/v1/me/profiles", """{"name":"Tablet"}""").bodyAsText())
            val tablet = client.signIn("anna", "annaheslo1")
            tablet.send("POST", "/api/v1/me/profile", """{"profileId":$p}""")
            assertEquals(HttpStatusCode.OK, tablet.get("/api/v1/auth/me").status)
            assertEquals(HttpStatusCode.NoContent, owner.send("DELETE", "/api/v1/me/profiles/$p").status)
            assertEquals(HttpStatusCode.Unauthorized, tablet.get("/api/v1/auth/me").status)
            assertEquals(HttpStatusCode.OK, owner.get("/api/v1/auth/me").status)
            assertEquals(HttpStatusCode.NotFound, owner.send("PATCH", "/api/v1/me/profiles/$p", """{"name":"X"}""").status)
        }

    @Test
    fun playbackPreferencesPerProfile() =
        testApplication {
            app()
            val o = client.signIn("ondrej", "dlouheheslo")
            val initial = o.get("/api/v1/me/preferences").bodyAsText()
            assertTrue("\"subtitleMode\":\"auto\"" in initial, initial)
            val saved =
                o.send(
                    "PUT",
                    "/api/v1/me/preferences",
                    """{"audioLanguage":"CS","subtitleLanguage":"en","subtitleMode":"always"}""",
                )
            assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
            val savedBody = saved.bodyAsText()
            assertTrue("\"audioLanguage\":\"cs\"" in savedBody, savedBody)
            val badMode = o.send("PUT", "/api/v1/me/preferences", """{"subtitleMode":"sometimes"}""")
            assertTrue(badMode.status.value in 400..422, "${badMode.status} ${badMode.bodyAsText()}")
            val badLanguage = o.send("PUT", "/api/v1/me/preferences", """{"audioLanguage":"čeština"}""")
            assertTrue(badLanguage.status.value in 400..422, "${badLanguage.status} ${badLanguage.bodyAsText()}")
            // The profile has its own preferences, the main profile stays unchanged.
            val p = idOf(o.send("POST", "/api/v1/me/profiles", """{"name":"Host"}""").bodyAsText())
            assertEquals(HttpStatusCode.NoContent, o.send("POST", "/api/v1/me/profile", """{"profileId":$p}""").status)
            val guest = o.get("/api/v1/me/preferences").bodyAsText()
            assertTrue("\"audioLanguage\":\"cs\"" !in guest, guest)
            o.send("PUT", "/api/v1/me/preferences", """{"audioLanguage":"en","subtitleMode":"off"}""")
            assertEquals(HttpStatusCode.NoContent, o.send("POST", "/api/v1/me/profile", """{"profileId":null}""").status)
            val main = o.get("/api/v1/me/preferences").bodyAsText()
            assertTrue("\"audioLanguage\":\"cs\"" in main, main)
        }
}
