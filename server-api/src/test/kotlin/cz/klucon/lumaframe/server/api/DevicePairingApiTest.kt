/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.domain.ServerInfo
import cz.klucon.lumaframe.server.platform.PasswordHasher
import cz.klucon.lumaframe.server.storage.AccountStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.TestDatabase
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Device pairing with a code: code → confirmation on the web → token for the app, one-time. */
class DevicePairingApiTest {
    private lateinit var db: Database
    private lateinit var auth: AuthService

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        auth = AuthService(AccountStore(db.dataSource), hasher = PasswordHasher(memoryKib = 1024, iterations = 1))
        auth.createUser("ondrej", "Ondřej", "dlouheheslo", Role.ADMIN)
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun field(
        body: String,
        name: String,
    ) = Regex("\"$name\":\"([^\"]+)\"").find(body)!!.groupValues[1]

    private suspend fun HttpClient.json(
        path: String,
        body: String,
        cookie: String? = null,
        csrf: String? = null,
    ): HttpResponse =
        post(path) {
            cookie?.let { header(HttpHeaders.Cookie, it) }
            csrf?.let { header(CSRF_HEADER, it) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    @Test
    fun deviceGetsTokenAfterCodeConfirmation() =
        testApplication {
            application { lumaframeApi(ServerInfo("Test", "0", "id"), auth = auth) }
            val start = client.json("/api/v1/auth/device", """{"device":"Sony TV"}""").bodyAsText()
            val deviceCode = field(start, "deviceCode")
            val userCode = field(start, "userCode")
            assertTrue(Regex("\\d{8}").matches(userCode), start)
            assertTrue("/#/pair?code=$userCode" in start, start)

            // until the user confirms, the app waits
            assertEquals(HttpStatusCode.Accepted, client.json("/api/v1/auth/device/token", """{"deviceCode":"$deviceCode"}""").status)
            // confirmation requires sign-in and a valid code
            assertEquals(HttpStatusCode.Unauthorized, client.json("/api/v1/auth/device/approve", """{"code":"$userCode"}""").status)
            val login = client.json("/api/v1/auth/login", """{"username":"ondrej","password":"dlouheheslo"}""")
            val cookie =
                login.headers
                    .getAll(HttpHeaders.SetCookie)!!
                    .first { it.startsWith(SESSION_COOKIE) }
                    .substringBefore(';')
            val csrf = field(login.bodyAsText(), "csrfToken")
            assertEquals(
                HttpStatusCode.NotFound,
                client.json("/api/v1/auth/device/approve", """{"code":"00000000"}""", cookie, csrf).status,
            )
            val spaced = userCode.chunked(4).joinToString(" ")
            assertEquals(
                HttpStatusCode.NoContent,
                client.json("/api/v1/auth/device/approve", """{"code":"$spaced"}""", cookie, csrf).status,
            )

            // the token only once, then the code is invalid
            val token = client.json("/api/v1/auth/device/token", """{"deviceCode":"$deviceCode"}""")
            assertEquals(HttpStatusCode.OK, token.status)
            val bearer = field(token.bodyAsText(), "token")
            assertEquals(HttpStatusCode.Gone, client.json("/api/v1/auth/device/token", """{"deviceCode":"$deviceCode"}""").status)
            assertEquals(
                HttpStatusCode.NotFound,
                client.json("/api/v1/auth/device/approve", """{"code":"$userCode"}""", cookie, csrf).status,
            )
            val me = client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer $bearer") }
            assertEquals(HttpStatusCode.OK, me.status)
            assertTrue("\"username\":\"ondrej\"" in me.bodyAsText())
        }

    @Test
    fun unknownDeviceCodeExpired() =
        testApplication {
            application { lumaframeApi(ServerInfo("Test", "0", "id"), auth = auth) }
            assertEquals(HttpStatusCode.Gone, client.json("/api/v1/auth/device/token", """{"deviceCode":"nic"}""").status)
        }
}
