/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/** An image ready to be sent. */
data class ServedImage(
    val path: Path,
    val contentType: String,
    /** Tag for the ETag: changes with the source and the width. */
    val tag: String,
)

/**
 * Image thumbnails (the originals stay with the media, the server only reads them). Widths are rounded to a fixed set
 * so the cache does not grow with every window size; the results are in `/cache/images` and when [maxCacheBytes] is
 * exceeded the least recently used ones are deleted. Formats ImageIO cannot handle (WebP) are sent as the original.
 */
class ImageService(
    cacheDir: Path,
    private val maxCacheBytes: Long = DEFAULT_CACHE_BYTES,
    private val covers: EmbeddedCovers? = null,
) {
    private val dir: Path = cacheDir.resolve("images")
    private val writes = AtomicInteger()

    init {
        System.setProperty("java.awt.headless", "true")
    }

    fun serve(
        source: Path,
        requestedWidth: Int?,
    ): ServedImage? = if (Files.isRegularFile(source)) prepared(source, requestedWidth) else null

    /** An image by its index path – including the embedded cover of an audio file. */
    fun serveStored(
        stored: String,
        requestedWidth: Int?,
    ): ServedImage? =
        (covers?.resolve(stored) ?: if (stored.startsWith(EmbeddedCovers.PREFIX)) null else Path.of(stored))?.let {
            serve(it, requestedWidth)
        }

    private fun prepared(
        source: Path,
        requestedWidth: Int?,
    ): ServedImage {
        val modified = Files.getLastModifiedTime(source).toMillis()
        val size = Files.size(source)
        val width = requestedWidth?.let { w -> WIDTHS.firstOrNull { it >= w } ?: WIDTHS.last() }
        val ext = MediaNames.extension(source.fileName.toString())
        val tag = sha256("$source|$size|$modified|${width ?: "original"}")
        val original = ServedImage(source, contentType(ext), tag)
        val outExt = if (ext == "png") "png" else "jpg"
        val cached = dir.resolve(tag.take(2)).resolve("$tag.$outExt")
        return when {
            width == null || ext !in RESIZABLE -> original
            Files.exists(cached) -> {
                runCatching { Files.setLastModifiedTime(cached, FileTime.from(Instant.now())) }
                ServedImage(cached, contentType(outExt), tag)
            }
            else -> resize(source, cached, width, outExt)?.let { ServedImage(it, contentType(outExt), tag) } ?: original
        }
    }

    private fun resize(
        source: Path,
        target: Path,
        width: Int,
        format: String,
    ): Path? {
        // a smaller original is not enlarged; a format ImageIO cannot handle is sent as the original
        // photos: rotate according to EXIF, the thumbnail carries no orientation (the browser rotates the original itself)
        val image =
            runCatching { ImageIO.read(source.toFile()) }
                .getOrNull()
                ?.let { oriented(it, Exif.read(source)?.orientation ?: 1) }
                ?.takeIf { it.width > width } ?: return null
        val height = (image.height.toLong() * width / image.width).toInt().coerceAtLeast(1)
        val type = if (format == "png") BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
        val scaled = BufferedImage(width, height, type)
        val g = scaled.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.drawImage(image, 0, 0, width, height, null)
        g.dispose()
        Files.createDirectories(target.parent)
        val temp = Files.createTempFile(target.parent, "resize", ".tmp")
        try {
            write(scaled, format, temp)
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
        if (writes.incrementAndGet() % CLEANUP_EVERY == 0) trim()
        return target
    }

    private fun write(
        image: BufferedImage,
        format: String,
        target: Path,
    ) {
        if (format == "png") {
            ImageIO.write(image, "png", target.toFile())
            return
        }
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val params =
            writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = JPEG_QUALITY
            }
        ImageIO.createImageOutputStream(target.toFile()).use { out ->
            writer.output = out
            writer.write(null, IIOImage(image, null, null), params)
        }
        writer.dispose()
    }

    /** Keeps the cache under the limit: deletes the least recently used thumbnails. */
    fun trim() {
        if (!Files.isDirectory(dir)) return
        val files =
            Files.walk(dir).use { s ->
                s
                    .filter { Files.isRegularFile(it) }
                    .map {
                        it to
                            Files.readAttributes(it, java.nio.file.attribute.BasicFileAttributes::class.java)
                    }.toList()
            }
        var total = files.sumOf { it.second.size() }
        for ((file, attrs) in files.sortedBy { it.second.lastModifiedTime() }) {
            if (total <= maxCacheBytes) break
            if (runCatching { Files.deleteIfExists(file) }.getOrDefault(false)) total -= attrs.size()
        }
    }

    private fun contentType(ext: String) =
        when (ext) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }

    private fun sha256(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        /** Allowed thumbnail widths (poster in the grid, detail, background). */
        val WIDTHS = listOf(160, 320, 480, 720, 1080, 1920)
        private val RESIZABLE = setOf("jpg", "jpeg", "png")
        private const val DEFAULT_CACHE_BYTES = 2L * 1024 * 1024 * 1024
        private const val CLEANUP_EVERY = 200
        private const val JPEG_QUALITY = 0.85f
    }
}

/** An image rotated according to EXIF Orientation (3 = 180°, 6 = 90° clockwise, 8 = 90° counter-clockwise); mirroring is ignored. */
private fun oriented(
    image: BufferedImage,
    orientation: Int,
): BufferedImage {
    val quarter = Math.PI / 2
    val (angle, w, h) =
        when (orientation) {
            3 -> Triple(Math.PI, image.width, image.height)
            6 -> Triple(quarter, image.height, image.width)
            8 -> Triple(-quarter, image.height, image.width)
            else -> return image
        }
    val out = BufferedImage(w, h, if (image.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    g.translate(w / 2.0, h / 2.0)
    g.rotate(angle)
    g.drawImage(image, -image.width / 2, -image.height / 2, null)
    g.dispose()
    return out
}
