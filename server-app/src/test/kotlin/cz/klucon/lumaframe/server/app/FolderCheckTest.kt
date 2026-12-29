/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FolderCheckTest {
    @Test
    fun disconnectedDiskIsReportedButANewEmptyLibraryIsNot() {
        val root = Files.createTempDirectory("lumaframe-folders")
        val seen = mutableSetOf<java.nio.file.Path>()
        val empty = Files.createDirectory(root.resolve("vod"))
        assertFalse(folderUnavailable(empty, seen), "an always empty folder (new library) is fine")
        val films = Files.createDirectory(root.resolve("films"))
        val file = Files.writeString(films.resolve("film.mkv"), "x")
        assertFalse(folderUnavailable(films, seen))
        Files.delete(file)
        assertTrue(folderUnavailable(films, seen), "it had files and is suddenly empty: an empty mount point")
        assertTrue(folderUnavailable(root.resolve("missing"), seen), "the folder does not exist")
        root.toFile().deleteRecursively()
    }
}
