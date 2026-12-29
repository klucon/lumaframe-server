/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.nameWithoutExtension

/**
 * Local trailers of a film (cinema mode) in the canonical layout (LIBRARY-TYPES.md, as tinyMediaManager writes it):
 * the `trailers` folder in the film folder, or a file `<film name>-trailer.<ext>` / `trailer.<ext>` next to the film.
 * Online trailers are only for add-ons.
 */
object LocalTrailers {
    fun find(movieFile: Path): Path? {
        val folder = movieFile.parent ?: return null
        return besideFilm(folder) ?: inTrailersFolder(folder)
    }

    private fun isVideo(p: Path) = p.isRegularFile() && p.extension.lowercase() in MediaNames.VIDEO_EXTENSIONS

    private fun besideFilm(folder: Path): Path? =
        runCatching {
            folder.listDirectoryEntries().filter(::isVideo).sorted().firstOrNull { p ->
                val name = p.nameWithoutExtension.lowercase()
                name == "trailer" || name.endsWith("-trailer")
            }
        }.getOrNull()

    private fun inTrailersFolder(folder: Path): Path? =
        listOf("trailers", "Trailers")
            .map(folder::resolve)
            .firstOrNull { it.isDirectory() }
            ?.let { sub ->
                runCatching {
                    Files.list(sub).use { s ->
                        s
                            .filter(::isVideo)
                            .sorted()
                            .findFirst()
                            .orElse(null)
                    }
                }.getOrNull()
            }
}
