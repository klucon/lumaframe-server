/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.domain.MetadataLocale
import cz.klucon.lumaframe.server.storage.SetupStore
import java.nio.file.Files
import java.nio.file.Path

/** Invalid library (type, name, folders). */
class InvalidLibraryException(
    message: String,
    /** Machine-readable reason for translating the message in the client. */
    val reason: String,
    val params: Map<String, String> = emptyMap(),
) : IllegalArgumentException(message)

/** Libraries with the same rules for the wizard and the administration. */
class LibraryService(
    private val store: SetupStore,
) {
    fun list(): List<Library> = store.libraries()

    fun add(
        name: String,
        typeCode: String,
        folders: List<String>,
    ): Library {
        val type = LibraryType.of(typeCode)
        val cleanName = name.trim()
        val paths = checkedFolders(folders)
        library(type != null, "library-type", mapOf("type" to typeCode)) { "Unknown library type '$typeCode'" }
        library(cleanName.length in 1..MAX_NAME, "library-name", mapOf("max" to MAX_NAME.toString())) {
            "The library name must have 1–$MAX_NAME characters"
        }
        // VOD has no folders – content comes from add-ons; all other types need at least one.
        library(paths.isNotEmpty() != type?.addonBacked, "library-folders") { "A library needs at least one folder" }
        return store.createLibrary(cleanName, type!!, paths)
    }

    /** Edit in the administration; a null value = unchanged. Returns null if the library does not exist. */
    fun update(
        id: Long,
        name: String?,
        typeCode: String?,
        folders: List<String>?,
    ): Library? {
        val type = typeCode?.let { LibraryType.of(it) }
        val cleanName = name?.trim()
        val paths = folders?.let(::checkedFolders)
        library(
            typeCode == null || type != null,
            "library-type",
            mapOf("type" to typeCode.orEmpty()),
        ) { "Unknown library type '$typeCode'" }
        library(cleanName == null || cleanName.length in 1..MAX_NAME, "library-name", mapOf("max" to MAX_NAME.toString())) {
            "The library name must have 1–$MAX_NAME characters"
        }
        val current = store.libraries().firstOrNull { it.id == id }
        val addonBacked = (type ?: current?.type)?.addonBacked == true
        library(paths == null || paths.isNotEmpty() != addonBacked, "library-folders") { "A library needs at least one folder" }
        library(
            type == null || current == null || type.addonBacked == current.type.addonBacked,
            "library-type",
            mapOf(
                "type" to typeCode.orEmpty(),
            ),
        ) {
            "The VOD type cannot be swapped with a library that has folders"
        }
        return store.updateLibrary(id, cleanName, type, paths)
    }

    /** Vault: the library is hidden behind the vault PIN. Returns null if the library does not exist. */
    fun setVault(
        id: Long,
        vault: Boolean,
    ): Library? = if (store.setVault(id, vault)) list().firstOrNull { it.id == id } else null

    /** Library metadata language: a code from [MetadataLocale.LANGUAGES], empty = server default. */
    fun setMetadataLanguage(
        id: Long,
        language: String,
    ): Library? {
        val clean = language.trim().ifEmpty { null }
        library(clean == null || clean in MetadataLocale.LANGUAGES, "language-unsupported", mapOf("language" to clean.orEmpty())) {
            "Unsupported metadata language '$clean'"
        }
        return if (store.setMetadataLanguage(id, clean)) list().firstOrNull { it.id == id } else null
    }

    /**
     * The "inbox" folder, empty = remove. Only movie, series and mixed libraries (name templates); the folder must not
     * overlap the library folders, the server must be allowed to write to it and it must be on the same disk as the library –
     * filing is only a rename, nothing is copied. Returns null if the library does not exist.
     */
    fun setInbox(
        id: Long,
        raw: String,
    ): Library? {
        val current = store.libraries().firstOrNull { it.id == id } ?: return null
        val inbox = raw.trim().ifEmpty { null }?.let(::checkedFolder)
        if (inbox != null) {
            library(current.type in INBOX_TYPES, "inbox-type") { "Only movie, series and mixed libraries have an inbox" }
            val path = Path.of(inbox)
            val taken =
                store.libraries().flatMap { lib -> lib.folders.filter { lib.id != id || it != current.inbox } }.map { Path.of(it) }
            library(taken.none { path.startsWith(it) || it.startsWith(path) }, "inbox-overlap", mapOf("path" to inbox)) {
                "The inbox must not overlap a library folder"
            }
            library(Files.isWritable(path), "inbox-unwritable", mapOf("path" to inbox)) { "The server cannot write to folder '$inbox'" }
            val target = current.libraryFolders.firstOrNull()?.let { Path.of(it) }
            library(target == null || sameDisk(path, target), "inbox-other-disk", mapOf("path" to inbox)) {
                "The inbox must be on the same disk as the library (filing only renames, it does not copy)"
            }
        }
        return if (store.setInbox(id, inbox)) list().firstOrNull { it.id == id } else null
    }

    private fun sameDisk(
        a: Path,
        b: Path,
    ) = runCatching { Files.getFileStore(a) == Files.getFileStore(b) }.getOrDefault(false)

    /** Removes a library (only the record on the server; the files on disk stay). */
    fun remove(id: Long): Boolean = store.deleteLibrary(id)

    private fun checkedFolders(folders: List<String>): List<String> =
        folders
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map(::checkedFolder)
            .distinct()

    /** The folder must exist and be readable for the server (in Docker it is a path inside the container). */
    private fun checkedFolder(raw: String): String {
        val path = runCatching { Path.of(raw) }.getOrNull()
        library(path != null, "folder-path", mapOf("path" to raw)) { "Invalid path '$raw'" }
        library(path!!.isAbsolute, "folder-relative", mapOf("path" to raw)) { "Path '$raw' must be absolute (for example /media/movies)" }
        val normalized = path.normalize()
        library(Files.isDirectory(normalized), "folder-missing", mapOf("path" to normalized.toString())) {
            "Folder '$normalized' does not exist (in Docker, mount it as a volume)"
        }
        library(Files.isReadable(normalized), "folder-unreadable", mapOf("path" to normalized.toString())) {
            "The server cannot read folder '$normalized' (check the permissions, PUID/PGID)"
        }
        return normalized.toString()
    }

    private inline fun library(
        condition: Boolean,
        reason: String,
        params: Map<String, String> = emptyMap(),
        message: () -> String,
    ) {
        if (!condition) throw InvalidLibraryException(message(), reason, params)
    }

    private companion object {
        const val MAX_NAME = 100
        val INBOX_TYPES = setOf(LibraryType.MOVIES, LibraryType.SHOWS, LibraryType.MIXED)
    }
}
