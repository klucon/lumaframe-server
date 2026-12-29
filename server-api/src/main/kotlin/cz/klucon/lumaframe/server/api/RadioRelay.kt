/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.extensions.live.PublicAddress
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** What a station plays: the current song from the stream (ICY `StreamTitle`), the last songs and the stream format. */
data class RadioNow(
    val title: String?,
    val history: List<Pair<String, Instant>>,
    val codec: String?,
    val bitrate: Int?,
    val sampleRate: Int?,
)

/** An upstream stream opened for relaying: its format from the headers and the ICY metadata interval (0 = none). */
class RadioUpstream(
    val connection: HttpURLConnection,
    val contentType: String,
    val codec: String?,
    val bitrate: Int?,
    val sampleRate: Int?,
    val metaInterval: Int,
)

/**
 * Internet radio without transcoding (big test 28. 12.): the server relays the original stream (FLAC stays FLAC, MP3 128 stays
 * MP3 128) instead of converting it to AAC through FFmpeg. While relaying it reads the song titles the station sends in the
 * stream (ICY metadata) and removes them from the audio. A ticket is an unguessable address of one station's stream, so the
 * players (`<audio>`, ExoPlayer) need no headers; it expires [TICKET_MS] after the last use.
 */
class RadioRelay(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    class Ticket(
        val station: Long,
        val url: String,
        val userAgent: String?,
        @Volatile var used: Long,
    )

    private val tickets = ConcurrentHashMap<String, Ticket>()
    private val playing = ConcurrentHashMap<Long, RadioNow>()
    private val listeners = AtomicInteger()
    private val random = SecureRandom()

    fun issue(
        station: Long,
        url: String,
        userAgent: String?,
    ): String {
        val now = clock()
        tickets.entries.removeIf { now - it.value.used > TICKET_MS }
        val token = ByteArray(TOKEN_BYTES).also(random::nextBytes).let(HexFormat.of()::formatHex)
        tickets[token] = Ticket(station, url, userAgent, now)
        return token
    }

    fun ticket(token: String): Ticket? = tickets[token]?.takeIf { clock() - it.used <= TICKET_MS }?.also { it.used = clock() }

    /** Streams being relayed now (the deploy waits for them like for live TV). */
    fun active(): Int = listeners.get()

    fun now(station: Long): RadioNow? = playing[station]

    /** Opens the upstream; redirects only to public addresses. Null = the station does not broadcast. */
    fun open(ticket: Ticket): RadioUpstream? {
        var url: String? = ticket.url
        var result: RadioUpstream? = null
        var hops = 0
        while (url != null && result == null && hops++ < MAX_REDIRECTS) {
            if (!PublicAddress.isPublicUrl(url)) break
            val connection = connect(url, ticket.userAgent)
            val code = connection.responseCode
            val from: String = url
            url = null
            when {
                code in REDIRECTS -> {
                    url = connection.getHeaderField("Location")?.let { URI(from).resolve(it).toString() }
                    connection.disconnect()
                }
                code == HttpURLConnection.HTTP_OK -> result = upstream(connection)
                else -> connection.disconnect()
            }
        }
        return result
    }

    /** Copies the audio to [out] without the metadata; the song titles are recorded for the station. */
    fun relay(
        ticket: Ticket,
        upstream: RadioUpstream,
        out: OutputStream,
    ) {
        listeners.incrementAndGet()
        try {
            java.io.BufferedInputStream(upstream.connection.inputStream, SNIFF_BYTES).use { input ->
                // Ogg says nothing about its content: FLAC inside Ogg is lossless, so the player shows FLAC, not OGG.
                val codec = if (upstream.codec == "ogg") oggCodec(peek(input)) else upstream.codec
                playing.merge(ticket.station, RadioNow(null, emptyList(), codec, upstream.bitrate, upstream.sampleRate)) { old, _ ->
                    old.copy(codec = codec, bitrate = upstream.bitrate, sampleRate = upstream.sampleRate)
                }
                if (upstream.metaInterval >
                    0
                ) {
                    copyIcy(input, out, upstream.metaInterval) { song(ticket.station, it) }
                } else {
                    copyFlushed(input, out)
                }
            }
        } finally {
            listeners.decrementAndGet()
            upstream.connection.disconnect()
        }
    }

    private fun song(
        station: Long,
        title: String,
    ) {
        playing.compute(station) { _, old ->
            val current = old ?: RadioNow(null, emptyList(), null, null, null)
            if (current.title == title) {
                current
            } else {
                current.copy(title = title, history = (listOf(title to Instant.ofEpochMilli(clock())) + current.history).take(HISTORY))
            }
        }
    }

    private fun connect(
        url: String,
        userAgent: String?,
    ): HttpURLConnection =
        (URI(url).toURL().openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Icy-MetaData", "1")
            setRequestProperty("User-Agent", userAgent ?: USER_AGENT)
        }

    private fun upstream(connection: HttpURLConnection): RadioUpstream {
        val type =
            connection.contentType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
                .orEmpty()
        // ice-audio-info: "samplerate=44100;bitrate=128;channels=2"
        val info =
            connection
                .getHeaderField("ice-audio-info")
                ?.split(';')
                ?.associate { it.substringBefore('=').trim().lowercase() to it.substringAfter('=').trim() }
                .orEmpty()
        val bitrate =
            connection
                .getHeaderField("icy-br")
                ?.substringBefore(',')
                ?.trim()
                ?.toIntOrNull() ?: info["bitrate"]?.toIntOrNull()
        val sampleRate = connection.getHeaderField("icy-sr")?.trim()?.toIntOrNull() ?: info["samplerate"]?.toIntOrNull()
        val interval =
            connection
                .getHeaderField("icy-metaint")
                ?.trim()
                ?.toIntOrNull()
                ?.takeIf { it in 1..MAX_META_INTERVAL } ?: 0
        // application/ogg (Icecast Ogg FLAC / Vorbis / Opus) goes to players as audio/ogg
        val contentType = if (type == "application/ogg") "audio/ogg" else type.ifEmpty { "audio/mpeg" }
        return RadioUpstream(connection, contentType, CODECS[type], bitrate?.takeIf { it > 0 }, sampleRate, interval)
    }

    companion object {
        const val TICKET_MS = 12 * 60 * 60_000L
        private const val TOKEN_BYTES = 16
        private const val MAX_REDIRECTS = 5
        private const val TIMEOUT_MS = 15_000
        private const val HISTORY = 10
        private const val MAX_META_INTERVAL = 1_048_576
        private const val USER_AGENT = "Lumaframe"
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)

        /** Codec by the stream's Content-Type. */
        val CODECS =
            mapOf(
                "audio/mpeg" to "mp3",
                "audio/mp3" to "mp3",
                "audio/aac" to "aac",
                "audio/aacp" to "aac",
                "audio/x-aac" to "aac",
                "audio/flac" to "flac",
                "audio/x-flac" to "flac",
                "audio/ogg" to "ogg",
                "application/ogg" to "ogg",
                "audio/opus" to "opus",
            )

        /** Contents types a player may get; anything else (an HTML page, a playlist) is not audio. */
        fun audio(contentType: String): Boolean = contentType.startsWith("audio/") || contentType == "application/ogg"

        /**
         * Copies an ICY stream: after every [interval] bytes of audio comes a length byte (×16) and the metadata, which
         * is not passed on; `StreamTitle='…';` goes to [onTitle].
         */
        fun copyIcy(
            input: InputStream,
            out: OutputStream,
            interval: Int,
            onTitle: (String) -> Unit,
        ) {
            val buffer = ByteArray(interval)
            var open = true
            while (open && readFully(input, buffer, interval)) {
                out.write(buffer, 0, interval)
                out.flush()
                val length = input.read().let { if (it < 0) -1 else it * META_BLOCK }
                val meta = ByteArray(length.coerceAtLeast(0))
                open = length >= 0 && readFully(input, meta, meta.size)
                if (open && meta.isNotEmpty()) streamTitle(meta)?.let(onTitle)
            }
        }

        private const val SNIFF_BYTES = 4096

        /** The first bytes of the stream without consuming them. */
        private fun peek(input: java.io.BufferedInputStream): ByteArray {
            input.mark(SNIFF_BYTES)
            val head = ByteArray(SNIFF_BYTES)
            val n = input.read(head).coerceAtLeast(0)
            input.reset()
            return head.copyOf(n)
        }

        /** The codec inside an Ogg stream by its first header: FLAC, Opus or Vorbis; otherwise ogg. */
        fun oggCodec(head: ByteArray): String {
            val text = String(head, Charsets.ISO_8859_1)
            return when {
                "\u007fFLAC" in text -> "flac"
                "OpusHead" in text -> "opus"
                "\u0001vorbis" in text -> "vorbis"
                else -> "ogg"
            }
        }

        /** A stream without metadata (Ogg FLAC …): every block goes to the player right away, nothing waits in a buffer. */
        fun copyFlushed(
            input: InputStream,
            out: OutputStream,
        ) {
            val buffer = ByteArray(COPY_BUFFER)
            var n = input.read(buffer)
            while (n >= 0) {
                out.write(buffer, 0, n)
                out.flush()
                n = input.read(buffer)
            }
        }

        private const val COPY_BUFFER = 16_384
        private const val META_BLOCK = 16
        private val TITLE = Regex("StreamTitle='(.*?)';", RegexOption.DOT_MATCHES_ALL)

        /** The song from a metadata block; UTF-8, otherwise ISO-8859-1. Empty or a bare separator = nothing. */
        fun streamTitle(meta: ByteArray): String? {
            val end = meta.indexOfFirst { it == 0.toByte() }.takeIf { it >= 0 } ?: meta.size
            val bytes = meta.copyOf(end)
            val text =
                try {
                    Charsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes))
                        .toString()
                } catch (_: CharacterCodingException) {
                    String(bytes, Charsets.ISO_8859_1)
                }
            return TITLE
                .find(text)
                ?.groupValues
                ?.get(1)
                ?.trim()
                ?.takeIf { it.any(Char::isLetterOrDigit) }
                ?.take(MAX_TITLE)
        }

        private const val MAX_TITLE = 300

        private fun readFully(
            input: InputStream,
            buffer: ByteArray,
            length: Int,
        ): Boolean {
            var read = 0
            while (read < length) {
                val n = input.read(buffer, read, length - read)
                if (n < 0) return false
                read += n
            }
            return true
        }
    }
}
