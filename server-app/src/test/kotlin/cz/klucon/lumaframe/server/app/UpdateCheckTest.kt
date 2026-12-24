/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import com.sun.net.httpserver.HttpServer
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateCheckTest {
    @Test
    fun versionsAreComparedSemantically() {
        assertTrue(isNewer("0.2.0", "0.1.0-dev+276fa4b"))
        assertTrue(isNewer("0.1.0", "0.1.0-dev+276fa4b"), "a release is newer than its development build")
        assertTrue(isNewer("v1.10.0", "1.9.3"))
        assertTrue(isNewer("1.0.0", "unknown"))
        assertFalse(isNewer("0.1.0", "0.1.0+abc"))
        assertFalse(isNewer("1.0.0-rc.1", "1.0.0"))
        assertFalse(isNewer("latest", "1.0.0"))
    }

    @Test
    fun checkStoresTheLatestReleaseAndReportsANewerOne() {
        TestDatabase.fresh().use { db ->
            var release = "v0.2.0"
            var agent: String? = null
            var status = 200
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/latest") { exchange ->
                agent = exchange.requestHeaders.getFirst("User-Agent")
                val body =
                    """{"tag_name":"$release","html_url":"https://example.org/r/$release","published_at":"2026-12-24T10:00:00Z",""" +
                        """"draft":false,"prerelease":false,"assets":[]}"""
                exchange.sendResponseHeaders(status, body.length.toLong())
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
            server.start()
            try {
                val url = "http://127.0.0.1:${server.address.port}/latest"
                val check = UpdateCheck(SetupStore(db.dataSource), "0.1.0", "LumaframeServer/0.1.0", url)
                assertNull(check.available(), "nothing before the first check")
                assertEquals("task.update-available", check.check().code)
                assertEquals("LumaframeServer/0.1.0", agent)
                val update = check.available()
                assertEquals("0.2.0", update?.version)
                assertEquals("https://example.org/r/v0.2.0", update?.url)
                release = "v0.1.0"
                assertEquals("task.up-to-date", check.check().code)
                assertNull(check.available())
                status = 503
                assertFailsWith<IllegalStateException> { check.check() }
            } finally {
                server.stop(0)
            }
        }
    }
}
