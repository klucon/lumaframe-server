/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.storage.CatalogStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ScanStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Photos: EXIF (date, orientation, camera, dimensions), album scan, thumbnail rotated according to EXIF. */
class PhotoTest {
    private val root: Path = createTempDirectory("lumaframe-photos")
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
        root.toFile().deleteRecursively() // only the test's own temporary folder
    }

    @Test
    fun exifFromJpeg() {
        val f = root.resolve("IMG_0001.jpg")
        Files.write(f, jpegWithExif(width = 40, height = 20, orientation = 6))
        val info = Exif.read(f)!!
        assertEquals(LocalDateTime.of(2025, 1, 28, 14, 30, 5), info.taken)
        assertEquals(6, info.orientation)
        assertEquals("Canon EOS 80D", info.camera, "the make is not repeated when the model contains it")
        assertEquals(40 to 20, info.width to info.height)
    }

    @Test
    fun pngDimensions() {
        val f = root.resolve("obrazek.png")
        ImageIO.write(BufferedImage(7, 3, BufferedImage.TYPE_INT_RGB), "png", f.toFile())
        assertEquals(7 to 3, Exif.read(f)!!.let { it.width to it.height })
    }

    @Test
    fun albumScanAndThumbnailRotation() {
        val album = root.resolve("fotky/2025-01-28 Vítání občánků")
        Files.createDirectories(album)
        Files.write(album.resolve("IMG_0001.jpg"), jpegWithExif(width = 400, height = 200, orientation = 6))
        ImageIO.write(BufferedImage(300, 100, BufferedImage.TYPE_INT_RGB), "png", album.resolve("kresba.png").toFile())
        Files.writeString(album.resolve("VID_0002.mp4"), "x")
        Files.writeString(album.resolve("poznamka.txt"), "x")
        db = TestDatabase.fresh()
        val catalog = CatalogStore(db.dataSource)
        val setup = SetupStore(db.dataSource)
        val scans = ScanStore(db.dataSource)
        val lib = setup.createLibrary("Fotky", LibraryType.PHOTOS, listOf(root.resolve("fotky").toString())).id
        val (scan, _) = scans.requestScan(lib)
        LibraryScanner(catalog, scans, setup).scan(lib, scan)
        assertEquals(2, catalog.counts().getValue(lib).photos)
        assertEquals(1, catalog.counts().getValue(lib).videos, "a phone video plays")
        assertEquals(
            "\"200x400\"",
            query(
                "SELECT f.value::text FROM item_field f JOIN item i ON i.id = f.item_id " +
                    "WHERE i.title = 'IMG_0001' AND f.field = 'dimensions'",
            ),
        )
        assertEquals("2025", query("SELECT year::text FROM item WHERE title = 'IMG_0001'"))
        // the thumbnail of a portrait photo (orientation 6) is rotated: an original wider than tall → taller than wide
        val images = ImageService(root.resolve("cache"))
        val thumb = images.serve(album.resolve("IMG_0001.jpg"), 100)!!
        val img = ImageIO.read(thumb.path.toFile())
        assertEquals(true, img.height > img.width, "rotated according to EXIF: ${img.width}x${img.height}")
    }

    private fun query(sql: String): String? =
        db.dataSource.connection.use { c ->
            c.prepareStatement(sql).use { st -> st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null } }
        }

    /** JPEG s APP1 EXIF (little-endian): Make, Model, Orientation, odkaz na Exif IFD s DateTimeOriginal. */
    private fun jpegWithExif(
        width: Int,
        height: Int,
        orientation: Int,
    ): ByteArray {
        val jpeg =
            ByteArrayOutputStream()
                .also {
                    ImageIO.write(
                        BufferedImage(width, height, BufferedImage.TYPE_INT_RGB),
                        "jpg",
                        it,
                    )
                }.toByteArray()
        val make = "Canon\u0000".toByteArray()
        val model = "Canon EOS 80D\u0000".toByteArray()
        val date = "2025:01:28 14:30:05\u0000".toByteArray()
        val ifd0 = 8
        val ifd0Size = 2 + 4 * 12 + 4
        val exifIfd = ifd0 + ifd0Size
        val exifSize = 2 + 12 + 4
        val data = exifIfd + exifSize
        val tiff = ByteBuffer.allocate(data + make.size + model.size + date.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        tiff
            .put('I'.code.toByte())
            .put('I'.code.toByte())
            .putShort(42)
            .putInt(ifd0)
        tiff.putShort(4)
        entry(tiff, 0x010F, 2, make.size, data)
        entry(tiff, 0x0110, 2, model.size, data + make.size)
        tiff
            .putShort(0x0112.toShort())
            .putShort(3)
            .putInt(1)
            .putShort(orientation.toShort())
            .putShort(0)
        entry(tiff, 0x8769, 4, 1, exifIfd)
        tiff.putInt(0)
        tiff.putShort(1)
        entry(tiff, 0x9003, 2, date.size, data + make.size + model.size)
        tiff.putInt(0)
        tiff.put(make).put(model).put(date)
        val payload = "Exif\u0000\u0000".toByteArray() + tiff.array()
        val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), ((payload.size + 2) shr 8).toByte(), (payload.size + 2).toByte()) + payload
        return jpeg.copyOfRange(0, 2) + app1 + jpeg.copyOfRange(2, jpeg.size)
    }

    private fun entry(
        b: ByteBuffer,
        tag: Int,
        type: Int,
        count: Int,
        value: Int,
    ) {
        b
            .putShort(tag.toShort())
            .putShort(type.toShort())
            .putInt(count)
            .putInt(value)
    }
}
