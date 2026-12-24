/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.domain.ServerInfo
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApiTest {
    private val info = ServerInfo(name = "Test", version = "0.1.0-test")

    @Test
    fun healthRespondsOk() =
        testApplication {
            application { lumaframeApi(info) }
            val response = client.get("/health")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("OK", response.bodyAsText())
        }

    @Test
    fun healthReportsUnavailableDatabase() =
        testApplication {
            application { lumaframeApi(info, isHealthy = { false }) }
            assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/health").status)
        }

    @Test
    fun webIsServedFromResources() =
        testApplication {
            application { lumaframeApi(info, webResources = "web-test") }
            val response = client.get("/")
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue("Lumaframe test" in response.bodyAsText())
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/system/info").status, "the API takes priority over the web")
        }

    @Test
    fun systemInfoReturnsNameAndVersion() =
        testApplication {
            application { lumaframeApi(info) }
            val response = client.get("/api/v1/system/info")
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.contentType()?.match(ContentType.Application.Json) == true)
            val body = response.bodyAsText()
            assertTrue("\"name\":\"Test\"" in body, body)
            assertTrue("\"version\":\"0.1.0-test\"" in body, body)
        }
}
