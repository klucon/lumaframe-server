/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.nio.file.Files
import java.nio.file.Path

/**
 * Scanner safeguard against loops of directory links: a link to an ancestor (or to itself) is skipped
 * and a path that is too deep is no longer traversed – this also stops two folders linking to each other.
 */
internal object FolderLoops {
    /** Maximum number of folders in an absolute path that the scanner still opens. */
    const val MAX_COMPONENTS = 64

    /** May the scanner enter the subfolder [child] of the folder [parent]? */
    fun enter(
        parent: Path,
        child: Path,
    ): Boolean =
        child.toAbsolutePath().nameCount <= MAX_COMPONENTS &&
            (!Files.isSymbolicLink(child) || runCatching { !parent.toRealPath().startsWith(child.toRealPath()) }.getOrDefault(false))
}
