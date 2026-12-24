/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library.renamer

import cz.klucon.lumaframe.server.storage.RenameOp
import java.nio.file.Path

/**
 * Why not to apply an operation: a previous step of the title failed, or the path leads outside the library folders (a safeguard
 * also for plans stored before the check at planning time).
 */
internal fun refusal(
    op: RenameOp,
    failed: Set<Long?>,
    folders: Collection<Path>,
): Pair<String, String>? =
    when {
        op.itemId in failed -> "skipped" to "A previous step of the title failed"
        // Source and target may lie in the library folders or in the inbox (an in-place rename before the folder is moved).
        !inside(op.target, folders) || !inside(op.source, folders) -> "failed" to "The path lies outside the library folders"
        else -> null
    }

/** Does the path (after normalising `..`) lie inside one of the folders? */
internal fun inside(
    path: String,
    roots: Collection<Path>,
): Boolean {
    val p = Path.of(path).toAbsolutePath().normalize()
    return roots.any { p.startsWith(it.toAbsolutePath().normalize()) }
}
