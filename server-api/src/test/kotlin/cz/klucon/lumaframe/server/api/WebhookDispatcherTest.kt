/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import com.sun.net.httpserver.HttpServer
import cz.klucon.lumaframe.server.storage.Webhook
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Webhook delivery: signature, headers and the result. */
class WebhookDispatcherTest {
    @Test
    fun signatureIsHmacOfTimestampAndBody() {
        // python3: hmac.new(b"secret", b"1700000000.{}", hashlib.sha256).hexdigest()
        assertEquals(
            "sha256=b8569b78799ff9e3cbff0fc2d63a33a2b57f3282abd07c37ae5e8e7d79a5f163",
            WebhookDispatcher.signature("secret", "1700000000", "{}"),
        )
        assertTrue(WebhookDispatcher.signature("secret", "1", "{}").matches(Regex("sha256=[0-9a-f]{64}")))
        assertTrue(WebhookDispatcher.signature("a", "1", "{}") != WebhookDispatcher.signature("b", "1", "{}"))
    }

    @Test
    fun testDelivery() {
        val received = mutableListOf<Triple<String?, String?, String>>()
        var status = 204
        var upgrade: String? = "not received"
        val server =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/hook") { ex ->
                    val body = ex.requestBody.readBytes().decodeToString()
                    val ts = ex.requestHeaders.getFirst("X-Lumaframe-Timestamp")
                    received += Triple(ex.requestHeaders.getFirst("X-Lumaframe-Signature"), ts, body)
                    upgrade = ex.requestHeaders.getFirst("Upgrade")
                    ex.sendResponseHeaders(status, -1)
                    ex.close()
                }
                start()
            }
        try {
            val hook =
                Webhook(1, "HA", "http://127.0.0.1:${server.address.port}/hook", "s3cret", listOf("test"), true, null, null, null)
            val dispatcher = WebhookDispatcher(noStore(), { "Domácí server" })
            val (ok, error) = dispatcher.test(hook)
            assertEquals(204, ok)
            assertNull(error)
            val (signature, ts, body) = received.single()
            assertEquals(WebhookDispatcher.signature("s3cret", ts!!, body), signature)
            assertNull(upgrade, "plain HTTP/1.1 without an h2c upgrade request")
            val json = Json.parseToJsonElement(body).jsonObject
            assertEquals("test", json["event"]?.jsonPrimitive?.content)
            assertEquals("Domácí server", json["server"]?.jsonPrimitive?.content)

            status = 500
            assertEquals("HTTP 500", dispatcher.test(hook).second)
            assertNotNull(dispatcher.test(hook.copy(url = "http://127.0.0.1:1/none")).second, "no answer")
            dispatcher.stop()
        } finally {
            server.stop(0)
        }
    }
}

/** A store without a database: recording the delivery result fails quietly. */
private fun noStore() =
    cz.klucon.lumaframe.server.storage.WebhookStore(
        java.lang.reflect.Proxy.newProxyInstance(
            javax.sql.DataSource::class.java.classLoader,
            arrayOf(javax.sql.DataSource::class.java),
        ) { _, _, _ -> throw java.sql.SQLException("no database") } as javax.sql.DataSource,
    )
