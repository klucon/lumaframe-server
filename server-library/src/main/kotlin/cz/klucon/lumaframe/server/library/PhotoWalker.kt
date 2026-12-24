/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

/**
 * Photos: every image is a `photo` item (album = folder, browsing by folders), a video from a phone
 * is a regular `video` (it plays). Capture date, orientation, dimensions and camera from EXIF; the image is also
 * its own preview (ImageService scales it according to the orientation).
 */
class PhotoWalker(
    private val stats: WalkStats = WalkStats(),
) {
    fun walk(root: Path): Sequence<ScannedItem> = folder(root, root, recurse = true)

    /** One top-level entry (incremental scan). */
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
            if (dir != root && MediaNames.ignoredFolder(dir.fileName.toString())) return@sequence
            val entries = runCatching { Files.list(dir).use { s -> s.toList() } }.getOrDefault(emptyList()).sorted()
            for (f in entries.filter { Files.isRegularFile(it) && !it.fileName.toString().startsWith(".") }) {
                val ext = MediaNames.extension(f.fileName.toString())
                when {
                    ext in EXTENSIONS -> photo(f)?.let { yield(it) }
                    MediaNames.isVideo(f.fileName.toString()) -> video(f)?.let { yield(it) }
                }
            }
            if (recurse) {
                for (sub in entries.filter {
                    Files.isDirectory(
                        it,
                    ) &&
                        FolderLoops.enter(dir, it)
                }) {
                    yieldAll(folder(root, sub, recurse = true))
                }
            }
        }

    private fun photo(path: Path): ScannedItem? {
        val file = scanned(path) ?: return null
        stats.filesSeen++
        val info = Exif.read(path)
        val title = MediaNames.baseName(path.fileName.toString())
        return ScannedItem(
            kind = KIND,
            path = path.toString(),
            title = title,
            year = info?.taken?.year,
            images = mapOf("poster" to path.toString()),
            files = listOf(file),
            fields =
                buildMap {
                    put("title", FieldValue(json(title), "filename"))
                    info?.taken?.let { put("taken", FieldValue(json(it.toString()), "tag")) }
                    info?.camera?.let { put("camera", FieldValue(json(it), "tag")) }
                    if (info?.width != null && info.height != null) {
                        val (w, h) = if (info.orientation in ROTATED) info.height to info.width else info.width to info.height
                        put("dimensions", FieldValue(json("${w}x$h"), "tag"))
                    }
                },
        )
    }

    private fun video(path: Path): ScannedItem? {
        val file = scanned(path) ?: return null
        stats.filesSeen++
        val title = MediaNames.baseName(path.fileName.toString())
        return ScannedItem(
            kind = "video",
            path = path.toString(),
            title = title,
            files = listOf(file),
            fields = mapOf("title" to FieldValue(json(title), "filename")),
        )
    }

    private fun scanned(path: Path): ScannedFile? =
        runCatching { ScannedFile(path, Files.size(path), Files.getLastModifiedTime(path).toInstant()) }.getOrNull()

    private fun json(text: String) = JsonPrimitive(text).toString()

    companion object {
        const val KIND = "photo"
        val EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "avif")

        /** EXIF orientations with the photo rotated by 90° (width ↔ height). */
        val ROTATED = setOf(5, 6, 7, 8)
    }
}
