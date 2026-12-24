/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library.renamer

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Folders on the path to [dir] that do not exist yet (from the top). */
internal fun missingDirs(dir: Path): List<Path> = generateSequence(dir) { it.parent }.takeWhile { !Files.exists(it) }.toList().asReversed()

/** Deletes a folder only when it is empty (the system refuses to delete a non-empty one). */
internal fun removeIfEmpty(dir: Path) {
    try {
        Files.deleteIfExists(dir)
    } catch (_: IOException) {
        // Something was added to it in the meantime – it stays.
    }
}
