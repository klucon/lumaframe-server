/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Photo data from EXIF (JPEG) or the header (PNG). */
data class PhotoInfo(
    val taken: LocalDateTime? = null,
    /** EXIF Orientation 1–8; 1 = no rotation. */
    val orientation: Int = 1,
    val width: Int? = null,
    val height: Int? = null,
    val camera: String? = null,
)

/**
 * Minimal EXIF reading without a third-party library: capture date (DateTimeOriginal, otherwise DateTime),
 * orientation, camera and dimensions. Reads only the start of the file; damaged data return whatever could be read.
 */
object Exif {
    private const val HEAD = 256 * 1024
    private const val TAG_ORIENTATION = 0x0112
    private const val TAG_MAKE = 0x010F
    private const val TAG_MODEL = 0x0110
    private const val TAG_DATETIME = 0x0132
    private const val TAG_EXIF_IFD = 0x8769
    private const val TAG_ORIGINAL = 0x9003
    private const val TAG_WIDTH = 0xA002
    private const val TAG_HEIGHT = 0xA003
    private const val TYPE_ASCII = 2
    private const val TYPE_SHORT = 3
    private const val TYPE_LONG = 4
    private const val ENTRY = 12
    private const val MAX_ENTRIES = 512
    private val DATE = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")
    private val PNG = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())

    fun read(path: Path): PhotoInfo? =
        runCatching {
            val head = Files.newInputStream(path).use { it.readNBytes(HEAD) }
            when {
                head.size > 2 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() -> jpeg(head)
                head.size > PNG_HEIGHT + 4 && head.copyOfRange(0, 4).contentEquals(PNG) ->
                    ByteBuffer.wrap(head).let { PhotoInfo(width = it.getInt(PNG_WIDTH), height = it.getInt(PNG_HEIGHT)) }
                else -> null
            }
        }.getOrNull()

    private const val PNG_WIDTH = 16
    private const val PNG_HEIGHT = 20

    /** JPEG segments: APP1 with EXIF and SOFn with dimensions. */
    private fun jpeg(b: ByteArray): PhotoInfo {
        var info = PhotoInfo()
        var i = 2
        while (i + SEGMENT_HEAD <= b.size && b[i] == 0xFF.toByte()) {
            val marker = b[i + 1].toInt() and 0xFF
            val start = i + SEGMENT_HEAD
            if (marker == APP1 && isExif(b, start)) info = tiff(b, start + EXIF_HEADER, info)
            if (marker in SOF && start + SOF_SIZE <= b.size) {
                return info.copy(width = info.width ?: u16(b, start + SOF_WIDTH), height = info.height ?: u16(b, start + SOF_HEIGHT))
            }
            if (marker == SOS) break // start of the image data
            i = start + u16(b, i + 2) - 2
        }
        return info
    }

    private fun isExif(
        b: ByteArray,
        start: Int,
    ) = start + EXIF_HEADER <= b.size && String(b, start, EXIF_MAGIC.length, Charsets.ISO_8859_1) == EXIF_MAGIC

    private fun u16(
        b: ByteArray,
        at: Int,
    ) = ((b[at].toInt() and BYTE_MASK) shl Byte.SIZE_BITS) or (b[at + 1].toInt() and BYTE_MASK)

    private const val SEGMENT_HEAD = 4
    private const val APP1 = 0xE1
    private const val SOS = 0xDA
    private const val EXIF_MAGIC = "Exif"
    private const val EXIF_HEADER = 6
    private const val SOF_SIZE = 5
    private const val SOF_HEIGHT = 1
    private const val SOF_WIDTH = 3

    /** SOFn markers with dimensions (without DHT 0xC4, JPG 0xC8 and DAC 0xCC). */
    private val SOF = (0xC0..0xCF).toSet() - setOf(0xC4, 0xC8, 0xCC)
    private const val VALUE = 8
    private const val COUNT = 4
    private const val INLINE = 4
    private const val U16_MASK = 0xFFFF
    private const val BYTE_MASK = 0xFF
    private const val U32_MASK = 0xFFFFFFFFL

    private fun tiff(
        b: ByteArray,
        base: Int,
        start: PhotoInfo,
    ): PhotoInfo {
        val buf = ByteBuffer.wrap(b)
        buf.order(if (b[base] == 'I'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        val tags = mutableMapOf<Int, Any>()
        ifd(buf, base, base + buf.getInt(base + 4), tags)
        (tags[TAG_EXIF_IFD] as? Long)?.let { ifd(buf, base, base + it.toInt(), tags) }
        val make = tags[TAG_MAKE] as? String
        val model = tags[TAG_MODEL] as? String
        val camera =
            when {
                model == null -> make
                make == null || model.startsWith(make, ignoreCase = true) -> model
                else -> "$make $model"
            }
        return start.copy(
            taken =
                ((tags[TAG_ORIGINAL] ?: tags[TAG_DATETIME]) as? String)?.let {
                    runCatching {
                        LocalDateTime.parse(
                            it,
                            DATE,
                        )
                    }.getOrNull()
                },
            orientation = (tags[TAG_ORIENTATION] as? Long)?.toInt()?.takeIf { it in 1..8 } ?: 1,
            width = (tags[TAG_WIDTH] as? Long)?.toInt()?.takeIf { it > 0 },
            height = (tags[TAG_HEIGHT] as? Long)?.toInt()?.takeIf { it > 0 },
            camera = camera,
        )
    }

    private fun ifd(
        buf: ByteBuffer,
        base: Int,
        at: Int,
        out: MutableMap<Int, Any>,
    ) {
        if (at < 0 || at + 2 > buf.limit()) return
        val count = (buf.getShort(at).toInt() and 0xFFFF).coerceAtMost(MAX_ENTRIES)
        for (n in 0 until count) {
            val e = at + 2 + n * ENTRY
            if (e + ENTRY > buf.limit()) return
            val tag = buf.getShort(e).toInt() and 0xFFFF
            val type = buf.getShort(e + 2).toInt() and 0xFFFF
            val len = buf.getInt(e + COUNT)
            when (type) {
                TYPE_SHORT -> out[tag] = (buf.getShort(e + VALUE).toLong() and U16_MASK.toLong())
                TYPE_LONG -> out[tag] = (buf.getInt(e + VALUE).toLong() and U32_MASK)
                TYPE_ASCII -> ascii(buf, if (len <= INLINE) e + VALUE else base + buf.getInt(e + VALUE), len)?.let { out[tag] = it }
            }
        }
    }

    private fun ascii(
        buf: ByteBuffer,
        at: Int,
        len: Int,
    ): String? {
        // Long: a sum from a damaged file must not overflow Int and request a huge allocation
        if (at < 0 || len <= 0 || at.toLong() + len > buf.limit()) return null
        val bytes = ByteArray(len).also { buf.get(at, it) }
        return String(bytes, Charsets.UTF_8).trimEnd('\u0000').trim().ifEmpty { null }
    }
}
