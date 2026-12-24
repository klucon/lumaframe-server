/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

/** Decoding NFO bytes to text. */
internal object NfoText {
    private val ENCODING = Regex("<\\?xml[^>]*encoding=[\"']([A-Za-z0-9._-]+)[\"']")
    private const val PROLOG_BYTES = 200

    /**
     * NFO text: UTF-8, otherwise the encoding from the XML header (`encoding="windows-1250"`), otherwise ISO-8859-1 – a file
     * in another encoding is no longer discarded as a whole.
     */
    fun decode(bytes: ByteArray): String {
        val utf8 =
            runCatching {
                Charsets.UTF_8
                    .newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(bytes))
                    .toString()
            }.getOrNull()
        val declared =
            ENCODING
                .find(String(bytes, 0, minOf(bytes.size, PROLOG_BYTES), Charsets.ISO_8859_1))
                ?.groupValues
                ?.get(1)
                ?.let { name ->
                    runCatching {
                        java.nio.charset.Charset
                            .forName(name)
                    }.getOrNull()
                }
        return utf8 ?: String(bytes, declared ?: Charsets.ISO_8859_1)
    }
}
