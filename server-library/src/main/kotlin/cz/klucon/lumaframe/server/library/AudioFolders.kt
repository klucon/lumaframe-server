/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant

/** A file in an audio library folder. */
class AudioEntry(
    val path: Path,
    val name: String,
    val size: Long,
    val modified: Instant,
)

/** Contents of an audio library folder (spoken word, music): subfolders and files in natural order. */
class AudioListing(
    val dirs: List<Path>,
    val files: List<AudioEntry>,
    val ignored: Boolean,
) {
    val audio: List<AudioEntry> get() = files.filter { AudioNames.isAudio(it.name) }

    fun image(vararg stems: String): String? {
        val images = files.filter { MediaNames.isImage(it.name) }
        val named = stems.firstNotNullOfOrNull { s -> images.firstOrNull { MediaNames.baseName(it.name).equals(s, ignoreCase = true) } }
        return (named ?: images.firstOrNull())?.path?.toString()
    }

    /** An image by name only (without falling back to the first image) – for example an artist photo. */
    fun namedImage(vararg stems: String): String? =
        files
            .filter { MediaNames.isImage(it.name) }
            .firstOrNull { f -> stems.any { MediaNames.baseName(f.name).equals(it, ignoreCase = true) } }
            ?.path
            ?.toString()

    /** Cover of a loose file: only an image with the same name (the others belong to other titles in the root). */
    fun cover(base: String): String? =
        files
            .firstOrNull {
                MediaNames.isImage(
                    it.name,
                ) &&
                    MediaNames.baseName(it.name).equals(base, ignoreCase = true)
            }?.path
            ?.toString()

    companion object {
        fun read(dir: Path): AudioListing {
            val dirs = mutableListOf<Path>()
            val files = mutableListOf<AudioEntry>()
            var ignored = false
            runCatching {
                Files.newDirectoryStream(dir).use { stream ->
                    for (child in stream) {
                        val name = child.fileName.toString()
                        val attrs = runCatching { Files.readAttributes(child, BasicFileAttributes::class.java) }.getOrNull() ?: continue
                        when {
                            name == ".ignore" -> ignored = true
                            name.startsWith(".") -> Unit
                            attrs.isDirectory -> if (!MediaNames.ignoredFolder(name) && FolderLoops.enter(dir, child)) dirs.add(child)
                            attrs.isRegularFile -> files.add(AudioEntry(child, name, attrs.size(), attrs.lastModifiedTime().toInstant()))
                        }
                    }
                }
            }
            dirs.sortWith(compareBy(AudioNames.NATURAL) { it.fileName.toString() })
            files.sortWith(compareBy(AudioNames.NATURAL) { it.name })
            return AudioListing(dirs, files, ignored)
        }
    }
}
