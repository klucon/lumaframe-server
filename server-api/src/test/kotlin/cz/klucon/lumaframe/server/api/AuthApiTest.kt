/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.domain.ServerInfo
import cz.klucon.lumaframe.server.platform.IpRange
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
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AuthApiTest {
    private lateinit var db: Database
    private lateinit var auth: AuthService

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        auth = AuthService(AccountStore(db.dataSource), hasher = PasswordHasher(memoryKib = 1024, iterations = 1))
        auth.createUser("anna", "Anna", "spravneheslo", Role.ADMIN)
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun ApplicationTestBuilder.app(proxies: List<IpRange> = emptyList()) =
        application { lumaframeApi(ServerInfo("Test", "0"), auth = auth, context = RequestContext(proxies)) }

    private suspend fun HttpClient.login(
        password: String = "spravneheslo",
        configure: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse =
        post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"anna","password":"$password"}""")
            configure()
        }

    private fun HttpResponse.sessionCookieHeader(): String? =
        headers.getAll(HttpHeaders.SetCookie)?.firstOrNull {
            it.startsWith("$SESSION_COOKIE=")
        }

    @Test
    fun signInSetsSecureCookie() =
        testApplication {
            app()
            val response = client.login()
            assertEquals(HttpStatusCode.OK, response.status)
            val cookie = assertNotNull(response.sessionCookieHeader())
            assertTrue("HttpOnly" in cookie, cookie)
            assertTrue("SameSite=Lax" in cookie, cookie)
            assertFalse(
                "Secure" in cookie,
                "over HTTP in a LAN it must not have Secure, otherwise the browser would not send the cookie: $cookie",
            )
            assertFalse("\$x-enc" in cookie, "internal Ktor markers do not belong in the header: $cookie")
            assertTrue("\"csrfToken\"" in response.bodyAsText())
        }

    @Test
    fun httpsAndClientIpOnlyFromTrustedProxy() {
        // The Ktor test engine reports the address "localhost", so the rules are checked directly with real IPs.
        val ctx = RequestContext(listOf(IpRange.parse("172.16.0.0/12")!!))
        assertTrue(ctx.isHttps("http", "172.18.0.1", "https"), "Caddy in Docker reports HTTPS")
        assertFalse(ctx.isHttps("http", "198.51.100.7", "https"), "a client from the internet cannot fake HTTPS")
        assertFalse(ctx.isHttps("http", "172.18.0.1", null))
        assertTrue(ctx.isHttps("https", "198.51.100.7", null))
        assertEquals("198.51.100.7", ctx.clientIp("172.18.0.1", "198.51.100.7"))
        assertEquals("198.51.100.7", ctx.clientIp("198.51.100.7", "1.2.3.4"))
    }

    @Test
    fun forgedHttpsHeaderFromUntrustedClientIsIgnored() =
        testApplication {
            app()
            val cookie = client.login { header("X-Forwarded-Proto", "https") }.sessionCookieHeader()
            assertFalse(cookie == null || "Secure" in cookie, cookie)
        }

    @Test
    fun wrongPasswordReturnsProblemJson() =
        testApplication {
            app()
            val response = client.login(password = "spatne")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals("application/problem+json", response.contentType()?.withoutParameters()?.toString())
            assertTrue("\"code\":\"invalid-credentials\"" in response.bodyAsText())
        }

    @Test
    fun sessionCsrfAndSignOut() =
        testApplication {
            app()
            val login = client.login()
            val cookie = login.sessionCookieHeader()!!.substringBefore(';')
            val csrf = Regex("\"csrfToken\":\"([^\"]+)\"").find(login.bodyAsText())!!.groupValues[1]
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, cookie) }.status)
            // sign-out without a CSRF token is rejected (protection against forged requests from foreign pages)
            assertEquals(HttpStatusCode.Forbidden, client.post("/api/v1/auth/logout") { header(HttpHeaders.Cookie, cookie) }.status)
            val logout =
                client.post("/api/v1/auth/logout") {
                    header(HttpHeaders.Cookie, cookie)
                    header(CSRF_HEADER, csrf)
                }
            assertEquals(HttpStatusCode.NoContent, logout.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, cookie) }.status)
        }

    @Test
    fun blockingReturns429WithRetryAfter() =
        testApplication {
            app()
            repeat(5) { client.login(password = "spatne$it") }
            val response = client.login()
            assertEquals(HttpStatusCode.TooManyRequests, response.status)
            assertNotNull(response.headers[HttpHeaders.RetryAfter])
        }
}
