/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library.renamer

import cz.klucon.lumaframe.server.library.MediaNames
import cz.klucon.lumaframe.server.storage.RenameTitle
import java.nio.file.Files
import java.nio.file.Path

// Helper paths for filing from the "inbox" folder.

/** The folder contains no videos other than the files of title [t] – the folder can be moved as a whole. */
internal fun onlyOwnVideos(
    folder: Path,
    t: RenameTitle,
): Boolean {
    val own = t.files.map { Path.of(it.path) }.toSet()
    return runCatching { Files.list(folder).use { s -> s.noneMatch { it !in own && isVideo(it) } } }.getOrDefault(false)
}

private fun isVideo(p: Path) = MediaNames.isVideo(p.fileName.toString())

/** The season folder [season] in the series [dir]: an existing one (`Season 1`, `S01` …), otherwise `Season 01`. */
internal fun seasonDir(
    dir: Path,
    season: Int,
): Path {
    val existing =
        runCatching {
            Files.list(dir).use { s ->
                s
                    .filter { Files.isDirectory(it) }
                    .filter {
                        SEASON_DIR
                            .find(it.fileName.toString())
                            ?.groupValues
                            ?.get(1)
                            ?.toIntOrNull() == season
                    }.findFirst()
                    .orElse(null)
            }
        }.getOrNull()
    return existing ?: dir.resolve(RenameTemplates.seasonFolder(season))
}

private val SEASON_DIR = Regex("(?i)^(?:season|series|s)[ ._-]*0*(\\d+)$")
