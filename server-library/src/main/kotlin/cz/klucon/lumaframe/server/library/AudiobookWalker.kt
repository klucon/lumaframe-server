/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.nio.file.Files
import java.nio.file.Path

/**
 * Spoken word (Audiobookshelf / Jellyfin conventions): title = a folder with audio files (the files are chapters,
 * also in CD 1, CD 2 … subfolders) or a standalone file in the library root (typically M4B). The author is the
 * top-level folder (`Author/Title/`), or part of an `Author - Title` name. Cover: cover / folder / front,
 * otherwise the first image in the folder; description from `desc.txt` / `description.txt`. The analysis reads M4B tags and chapters.
 */
class AudiobookWalker(
    private val stats: WalkStats = WalkStats(),
) {
    fun walk(root: Path): Sequence<ScannedItem> = folder(root, root, recurse = true)

    /** One top-level entry (incremental scan): an author / title folder or a loose file in the root. */
    fun walkTop(
        root: Path,
        top: Path,
    ): Sequence<ScannedItem> =
        when {
            !Files.exists(top) -> emptySequence()
            Files.isDirectory(top) -> folder(root, top, recurse = true)
            else -> folder(root, root, recurse = false).filter { item -> item.files.any { it.path == top } }
        }

    private fun folder(
        root: Path,
        dir: Path,
        recurse: Boolean,
    ): Sequence<ScannedItem> =
        sequence {
            val l = AudioListing.read(dir)
            if (l.ignored) return@sequence
            val discs = l.dirs.filter { AudioNames.isDiscFolder(it.fileName.toString()) }
            if (dir == root) {
                for (f in l.audio) yield(single(root, f, l))
            } else {
                book(root, dir, l, discs)?.let { yield(it) }
            }
            if (recurse) for (sub in l.dirs - discs.toSet()) yieldAll(folder(root, sub, recurse = true))
        }

    private fun book(
        root: Path,
        dir: Path,
        l: AudioListing,
        discs: List<Path>,
    ): ScannedItem? {
        val files = l.audio + discs.flatMap { AudioListing.read(it).audio }
        if (files.isEmpty()) return null
        stats.filesSeen += files.size
        val parsed = MediaNames.parseTitle(dir.fileName.toString())
        val (author, title) = authorAndTitle(root, dir, parsed.title)
        return ScannedItem(
            kind = KIND,
            path = dir.toString(),
            title = title,
            year = parsed.year,
            plot = description(l),
            people = author?.let { listOf(ScannedPerson("author", it, null, null)) }.orEmpty(),
            images = mapOf("poster" to (l.image(*COVERS) ?: EmbeddedCovers.of(files.first().path))),
            files = files.mapIndexed { i, f -> ScannedFile(f.path, f.size, f.modified, part = i + 1) },
        )
    }

    /** A loose file in the library root is a standalone title (typically M4B with chapters). */
    private fun single(
        root: Path,
        f: AudioEntry,
        l: AudioListing,
    ): ScannedItem {
        stats.filesSeen++
        val base = MediaNames.baseName(f.name)
        val parsed = MediaNames.parseTitle(base)
        val (author, title) = authorAndTitle(root, f.path, parsed.title)
        return ScannedItem(
            kind = KIND,
            path = f.path.toString(),
            title = title,
            year = parsed.year,
            people = author?.let { listOf(ScannedPerson("author", it, null, null)) }.orEmpty(),
            images = mapOf("poster" to (l.cover(base) ?: EmbeddedCovers.of(f.path))),
            files = listOf(ScannedFile(f.path, f.size, f.modified)),
        )
    }

    /** Author from the top-level folder (`Author/…/Title`), otherwise from an `Author - Title` name. */
    private fun authorAndTitle(
        root: Path,
        path: Path,
        title: String,
    ): Pair<String?, String> {
        val rel = root.relativize(path)
        if (rel.nameCount >= 2) return MediaNames.readable(rel.getName(0).toString()) to title
        val split = title.split(AUTHOR_SEPARATOR, limit = 2)
        return if (split.size == 2 && split.all { it.isNotBlank() }) split[0].trim() to split[1].trim() else null to title
    }

    private fun description(l: AudioListing): String? =
        l.files
            .firstOrNull { it.name.lowercase() in DESCRIPTIONS }
            ?.let { runCatching { Files.readString(it.path).trim().take(MAX_DESCRIPTION) }.getOrNull() }
            ?.takeIf { it.isNotEmpty() }

    private companion object {
        const val KIND = "audiobook"
        const val MAX_DESCRIPTION = 4000
        val AUTHOR_SEPARATOR = Regex("\\s+[-–]\\s+")
        val COVERS = arrayOf("cover", "folder", "front", "poster")
        val DESCRIPTIONS = setOf("desc.txt", "description.txt")
    }
}
