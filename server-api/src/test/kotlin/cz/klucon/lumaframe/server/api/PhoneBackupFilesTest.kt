/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import java.nio.file.Files
import java.security.MessageDigest
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Photo backup from phones. */
class PhoneBackupFilesTest {
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun names() {
        assertEquals("IMG_0001.jpg", PhoneBackupFiles.safeName("DCIM/Camera/IMG_0001.JPG".replace(".JPG", ".jpg")))
        assertEquals("a_b.mp4", PhoneBackupFiles.safeName("../a:b.MP4")?.lowercase())
        assertNull(PhoneBackupFiles.safeName("skript.sh"))
        assertNull(PhoneBackupFiles.safeName(null))
    }

    @Test
    fun foldersByUserAndDate() {
        val root = Files.createTempDirectory("backup")
        val folder = PhoneBackupFiles.folder(root, "../ondra", 1_767_225_600_000, ZoneOffset.UTC)
        assertEquals(root.resolve("_ondra/2026/01"), folder)
    }

    @Test
    fun storesWithHashCheckAndFreeNames() {
        val root = Files.createTempDirectory("backup")
        val bytes = "photo".toByteArray()
        val first = PhoneBackupFiles.store(bytes.inputStream(), root, "a.jpg", sha(bytes), 1_000)
        val second = PhoneBackupFiles.store(bytes.inputStream(), root, "a.jpg", sha(bytes), 1_000)
        assertEquals(root.resolve("a.jpg"), first?.first)
        assertEquals(root.resolve("a (1).jpg"), second?.first)
        assertNull(PhoneBackupFiles.store(bytes.inputStream(), root, "b.jpg", "0".repeat(64), 1_000))
        assertNull(PhoneBackupFiles.store(bytes.inputStream(), root, "c.jpg", sha(bytes), 2))
        assertTrue(Files.list(root).use { files -> files.noneMatch { it.fileName.toString().endsWith(".part") } })
    }
}
