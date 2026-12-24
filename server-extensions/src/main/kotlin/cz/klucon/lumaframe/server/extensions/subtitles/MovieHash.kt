/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.subtitles

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * File hash according to OpenSubtitles: size + the sum of 64-bit numbers (little-endian) from the first and last
 * 64 kB, as 16 hex characters. A file smaller than 128 kB has no hash.
 */
object MovieHash {
    private const val CHUNK = 64 * 1024

    fun of(path: Path): String? =
        runCatching {
            FileChannel.open(path, StandardOpenOption.READ).use { ch ->
                val size = ch.size()
                if (size < 2L * CHUNK) return null
                var hash = size
                for (offset in listOf(0L, size - CHUNK)) {
                    val buffer = ByteBuffer.allocate(CHUNK).order(ByteOrder.LITTLE_ENDIAN)
                    var read = 0
                    while (buffer.hasRemaining() && read >= 0) read = ch.read(buffer, offset + buffer.position())
                    buffer.flip()
                    while (buffer.remaining() >= Long.SIZE_BYTES) hash += buffer.long
                }
                "%016x".format(hash)
            }
        }.getOrNull()
}
