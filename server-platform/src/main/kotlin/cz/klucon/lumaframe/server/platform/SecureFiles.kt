/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

/** Writing sensitive files: first a temporary file with the right permissions, then a hard link that never overwrites an existing file. */
internal object SecureFiles {
    /**
     * Writes [bytes] to [file]. When [file] already exists, nothing is overwritten and false is returned.
     * On file systems without POSIX permissions (for example Docker Desktop shared folders) it writes without them.
     */
    fun writeNew(
        file: Path,
        bytes: ByteArray,
        permissions: String,
    ): Boolean {
        if (Files.exists(file)) return false
        val tmp = file.resolveSibling(".${file.fileName}.tmp")
        Files.deleteIfExists(tmp) // only our own temporary file from an interrupted attempt
        val options = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        val channel =
            if (supportsPosix(file)) {
                Files.newByteChannel(tmp, options, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions)))
            } else {
                Files.newByteChannel(tmp, options)
            }
        channel.use {
            it.write(ByteBuffer.wrap(bytes))
        }
        // A hard link never overwrites an existing file (unlike a rename, which overwrites on Linux).
        // When the file system does not support hard links, a non-replacing move is used.
        return try {
            try {
                Files.createLink(file, tmp)
            } catch (_: UnsupportedOperationException) {
                Files.move(tmp, file)
            }
            true
        } catch (_: FileAlreadyExistsException) {
            false
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun supportsPosix(file: Path): Boolean = "posix" in file.fileSystem.supportedFileAttributeViews()
}
