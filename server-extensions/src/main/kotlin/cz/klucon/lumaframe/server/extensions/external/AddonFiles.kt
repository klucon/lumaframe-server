/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.external

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Files from add-on settings: a playlist or guide stored on the server disk. The add-on runs in a sandbox without
 * disk access – the server copies the file to `<add-ons folder>/files/<id>` and the runner mounts it read-only into
 * the add-on as [MOUNT]. In the settings the add-on gets, the path is replaced with the path inside the sandbox.
 */
object AddonFiles {
    const val MOUNT = "/files"
    const val MAX_BYTES = 256L * 1024 * 1024
    private const val NAME_HEX = 16
    private val REF = Regex("^$MOUNT/([0-9a-f]{$NAME_HEX}\\.[a-z0-9]{1,4})$")

    /** The file at the given path is usable: regular, readable and not larger than [MAX_BYTES]. */
    fun usable(path: String): Boolean =
        runCatching { Path.of(path) }.getOrNull()?.let { p ->
            Files.isRegularFile(p) && Files.isReadable(p) && Files.size(p) <= MAX_BYTES
        } ==
            true

    fun dir(
        root: Path,
        addonId: String,
    ): Path = root.resolve("files").resolve(addonId)

    /** The setting value with file lines replaced by the sandbox path; copies the files when they changed. */
    fun stage(
        root: Path,
        addonId: String,
        value: String,
    ): String {
        val lines = AddonEndpoint.lines(value)
        if (lines.none(AddonEndpoint::isFile)) return value
        return lines.joinToString(
            "\n",
        ) { line -> if (AddonEndpoint.isFile(line)) "$MOUNT/" + copy(Path.of(line), dir(root, addonId)) else line }
    }

    /** The add-on file by its sandbox path (the server reads an XMLTV guide from a file itself), or null. */
    fun resolve(
        root: Path,
        addonId: String,
        ref: String,
    ): Path? =
        REF
            .matchEntire(ref)
            ?.groupValues
            ?.get(1)
            ?.let { dir(root, addonId).resolve(it) }
            ?.takeIf { Files.isRegularFile(it) }

    private fun copy(
        source: Path,
        dir: Path,
    ): String {
        if (!usable(source.toString())) throw AddonProviderFailure("provider-error")
        val name = name(source.toString())
        val target = dir.resolve(name)
        val modified = Files.getLastModifiedTime(source)
        val current =
            Files.isRegularFile(target) && Files.size(target) == Files.size(source) && Files.getLastModifiedTime(target) == modified
        if (!current) {
            try {
                Files.createDirectories(dir)
                val temp = Files.createTempFile(dir, ".copy", ".tmp")
                try {
                    Files.copy(source, temp, StandardCopyOption.REPLACE_EXISTING)
                    Files.setLastModifiedTime(temp, modified)
                    runCatching {
                        Files.setPosixFilePermissions(
                            temp,
                            java.nio.file.attribute.PosixFilePermissions
                                .fromString("rw-r-----"),
                        )
                    }
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    Files.deleteIfExists(temp)
                }
            } catch (_: IOException) {
                throw AddonProviderFailure("provider-error")
            }
        }
        return name
    }

    private fun name(path: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(path.toByteArray())
        val hex = digest.joinToString("") { "%02x".format(it) }.take(NAME_HEX)
        return hex + "." + path.substringAfterLast('.').lowercase()
    }
}
