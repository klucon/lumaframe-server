/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Internet radio relayed without transcoding (big test 28. 12.). */
class RadioRelayTest {
    private fun meta(text: String): ByteArray {
        val bytes = text.toByteArray()
        val blocks = (bytes.size + 15) / 16
        return byteArrayOf(blocks.toByte()) + bytes.copyOf(blocks * 16)
    }

    @Test
    fun metadataIsRemovedAndSongsRead() {
        val audio1 = ByteArray(8) { 1 }
        val audio2 = ByteArray(8) { 2 }
        val stream = audio1 + meta("StreamTitle='Kryštof – Atlantida';StreamUrl='';") + audio2 + byteArrayOf(0) + ByteArray(3) { 3 }
        val out = ByteArrayOutputStream()
        val titles = mutableListOf<String>()
        RadioRelay.copyIcy(ByteArrayInputStream(stream), out, 8) { titles += it }
        assertContentEquals(audio1 + audio2, out.toByteArray(), "only audio, an incomplete last block is dropped")
        assertEquals(listOf("Kryštof – Atlantida"), titles)
    }

    @Test
    fun streamWithoutMetadataIsFlushedAsItComes() {
        var flushes = 0
        val out =
            object : ByteArrayOutputStream() {
                override fun flush() {
                    flushes++
                }
            }
        val data = ByteArray(40_000) { (it % 7).toByte() }
        RadioRelay.copyFlushed(ByteArrayInputStream(data), out)
        assertContentEquals(data, out.toByteArray())
        assertEquals(true, flushes >= 3, "every block goes out right away (Ogg FLAC waited in a buffer)")
    }

    @Test
    fun titleEncodingAndEmptyTitles() {
        assertEquals("Café", RadioRelay.streamTitle("StreamTitle='Café';".toByteArray(Charsets.ISO_8859_1)), "not UTF-8 = ISO-8859-1")
        assertNull(RadioRelay.streamTitle("StreamTitle=' - ';".toByteArray()), "a bare separator is not a song")
        assertNull(RadioRelay.streamTitle("StreamTitle='';".toByteArray()))
        assertNull(RadioRelay.streamTitle("nothing".toByteArray()))
    }

    @Test
    fun ticketsExpire() {
        var now = 0L
        val relay = RadioRelay { now }
        val token = relay.issue(7, "https://example.com/stream", null)
        assertEquals(32, token.length)
        assertEquals(7, assertNotNull(relay.ticket(token)).station)
        now += RadioRelay.TICKET_MS + 1
        assertNull(relay.ticket(token))
        assertNull(relay.ticket("unknown"))
    }

    @Test
    fun codecsByContentType() {
        assertEquals("flac", RadioRelay.CODECS["audio/flac"])
        assertEquals("aac", RadioRelay.CODECS["audio/aacp"])
        assertEquals(true, RadioRelay.audio("application/ogg"))
        assertEquals("ogg", RadioRelay.CODECS["application/ogg"])
        assertEquals("flac", RadioRelay.oggCodec("OggS\u0000\u0002....\u007fFLAC\u0001\u0000".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("opus", RadioRelay.oggCodec("OggS....OpusHead".toByteArray()))
        assertEquals("ogg", RadioRelay.oggCodec(ByteArray(0)))
        assertEquals(false, RadioRelay.audio("text/html"))
    }
}
