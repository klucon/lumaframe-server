/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FolderLoopsTest {
    @Test
    fun parentLinkIsSkipped() {
        // a loop of directory links must not make the scanner loop forever
        val root = Files.createTempDirectory("loops")
        try {
            val films = root.resolve("Filmy/Akční").createDirectories()
            val loop = Files.createSymbolicLink(films.resolve("zpet"), root.resolve("Filmy"))
            val other = Files.createSymbolicLink(films.resolve("jinam"), root.resolve("Jinde").createDirectories())
            assertFalse(FolderLoops.enter(films, loop), "link to an ancestor")
            assertTrue(FolderLoops.enter(films, other), "a link elsewhere is fine")
            assertTrue(FolderLoops.enter(root, root.resolve("Filmy")), "a regular folder")
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
