/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** A file from the provider through the server: whole, with an offset, and only from a confirmed address. */
class VodFileStreamsTest {
    private val data = ByteArray(1000) { (it % 251).toByte() }
    private lateinit var upstream: HttpServer
    private lateinit var other: HttpServer
    private val endpoint get() = "127.0.0.1:${upstream.address.port}"
    private val base get() = "http://$endpoint"

    @BeforeTest
    fun start() {
        upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/movie/u/p/1.mp4") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            if (range == null) {
                ex.responseHeaders.add("Content-Type", "application/octet-stream")
                ex.sendResponseHeaders(200, data.size.toLong())
                ex.responseBody.use { it.write(data) }
            } else {
                val from = range.removePrefix("bytes=").substringBefore('-').toInt()
                ex.responseHeaders.add("Content-Range", "bytes $from-${data.size - 1}/${data.size}")
                ex.sendResponseHeaders(206, (data.size - from).toLong())
                ex.responseBody.use { it.write(data, from, data.size - from) }
            }
        }
        upstream.createContext("/movie/u/p/2.mp4") { ex ->
            ex.responseHeaders.add("Location", "/movie/u/p/1.mp4")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        upstream.createContext("/movie/u/p/3.mp4") { ex ->
            ex.responseHeaders.add("Location", "http://127.0.0.1:${other.address.port}/secret")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        upstream.start()
        other.start()
    }

    @AfterTest
    fun stop() {
        upstream.stop(0)
        other.stop(0)
    }

    @Test
    fun ticketOnlyForConfirmedServer() {
        val streams = VodFileStreams()
        assertNull(streams.open("http://127.0.0.1:1/movie/1.mp4", listOf(endpoint)))
        val playback = fileStreamPlayback(streams, JsonObject(mapOf("url" to JsonPrimitive("$base/movie/u/p/1.mp4"))), listOf(endpoint))
        assertNotNull(playback)
        assertEquals("file", playback.vodText("protocol"))
        assertEquals(false, playback.vodText("url")!!.contains("/u/p/"), "the client must not see the address with the password")
    }

    @Test
    fun streamsWholeFileWithRangeAndRedirects() =
        testApplication {
            val streams = VodFileStreams()
            application {
                install(PartialContent)
                routing { vodFileStreamRoute(streams) }
            }
            val whole = streams.open("$base/movie/u/p/1.mp4", listOf(endpoint))!!
            val response = client.get("/api/v1/vod/stream/$whole")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("video/mp4", response.headers[HttpHeaders.ContentType])
            assertContentEquals(data, response.bodyAsBytes())

            val seek = client.get("/api/v1/vod/stream/$whole") { header(HttpHeaders.Range, "bytes=900-") }
            assertEquals(HttpStatusCode.PartialContent, seek.status)
            assertEquals("bytes 900-999/1000", seek.headers[HttpHeaders.ContentRange])
            assertContentEquals(data.copyOfRange(900, 1000), seek.bodyAsBytes())

            val redirected = streams.open("$base/movie/u/p/2.mp4", listOf(endpoint))!!
            assertContentEquals(data, client.get("/api/v1/vod/stream/$redirected").bodyAsBytes())

            // A redirect into the local network outside the confirmed address is not followed.
            val local = streams.open("$base/movie/u/p/3.mp4", listOf(endpoint))!!
            assertEquals(HttpStatusCode.BadGateway, client.get("/api/v1/vod/stream/$local").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/vod/stream/neplatny").status)
        }
}
