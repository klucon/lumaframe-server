/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.subtitles

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.SubtitleHit
import cz.klucon.lumaframe.server.extensions.SubtitleProvider
import cz.klucon.lumaframe.server.extensions.SubtitleRequest
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.SubtitleDownload
import cz.klucon.lumaframe.server.storage.SubtitleStore
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.time.Instant

/** A subtitle search or download error; [reason] = a machine-readable reason for the client. */
class SubtitleException(
    val reason: String,
    message: String,
) : RuntimeException(message)

/** Search results: subtitles per add-on and add-on errors (for example an invalid key). */
data class SubtitleSearch(
    val hits: List<Pair<String, SubtitleHit>>,
    val errors: Map<String, String>,
)

/**
 * Subtitles from add-ons: search for a video file (hash, ID, season and episode) and download next to the video as
 * `Video.en.srt` (`.forced`, `.sdh`). Writes only a new file – an existing one is never overwritten; downloaded subtitles
 * can be removed again (only if the file has not changed since the download). After writing the title folder is rescanned.
 */
class SubtitleService(
    private val registry: ExtensionRegistry,
    private val store: SubtitleStore,
    private val libraries: () -> List<Library>,
    /** The library and top-level folders to rescan. */
    private val onChanged: (Long, List<String>) -> Unit = { _, _ -> },
) {
    fun search(
        fileId: Long,
        languages: List<String>,
    ): SubtitleSearch? {
        val target = store.target(fileId) ?: return null
        val library = libraries().firstOrNull { it.id == target.libraryId }
        val request =
            SubtitleRequest(
                if (target.kind == "episode") "episode" else "movie",
                target.title,
                target.year,
                target.ids,
                target.season,
                target.episode,
                languages.filter { LANGUAGE.matches(it) },
                MovieHash.of(Path.of(target.path)),
            )
        val hits = mutableListOf<Pair<String, SubtitleHit>>()
        val errors = mutableMapOf<String, String>()
        for ((provider, context) in registry.active(SubtitleProvider::class.java, library)) {
            val id = provider.manifest.id
            runCatching { provider.subtitles(request, context) }
                .onSuccess { found -> found.forEach { hits += id to it } }
                .onFailure { e -> errors[id] = failed(provider, EventText.of("addon.op.subtitle-search", "Subtitle search"), e) }
        }
        return SubtitleSearch(hits, errors)
    }

    /** Downloads subtitles [hitId] from the add-on [providerId] next to the video; returns the download record. */
    fun download(
        fileId: Long,
        providerId: String,
        hitId: String,
        language: String,
        forced: Boolean,
        sdh: Boolean,
    ): SubtitleDownload {
        val target = store.target(fileId) ?: fail("not-found", "File does not exist")
        if (!LANGUAGE.matches(language)) fail("language", "Invalid language '$language'")
        val library = libraries().firstOrNull { it.id == target.libraryId }
        val (provider, context) =
            registry.active(SubtitleProvider::class.java, library).firstOrNull { it.first.manifest.id == providerId }
                ?: fail("provider", "The subtitle add-on is not enabled for this library")
        val video = Path.of(target.path)
        val base = video.fileName.toString().substringBeforeLast('.')
        val suffix = listOfNotNull(language, "forced".takeIf { forced }, "sdh".takeIf { sdh }).joinToString(".")
        val file =
            runCatching { provider.download(hitId, context) }
                .getOrElse { e ->
                    fail("provider-error", failed(provider, EventText.of("addon.op.subtitle-download", "Subtitle download"), e))
                }
        if (file.content.isEmpty() ||
            file.content.size > MAX_BYTES
        ) {
            fail("invalid", "The downloaded subtitles are empty or too large")
        }
        val path = video.resolveSibling("$base.$suffix.${file.format}")
        write(path, file.content, video)
        val record =
            SubtitleDownload(0, fileId, target.libraryId, path.toString(), language, providerId, file.content.size.toLong(), Instant.now())
        val id = store.record(record, hitId)
        changed(target.libraryId, path)
        return record.copy(id = id)
    }

    fun downloads(fileId: Long): List<SubtitleDownload> = store.downloads(fileId)

    /** Removes downloaded subtitles; the file is deleted only when it has not changed since the download. null = no record. */
    fun remove(id: Long): Boolean? {
        val d = store.download(id) ?: return null
        val path = Path.of(d.path)
        val same = !Files.exists(path) || runCatching { Files.size(path) == d.sizeBytes }.getOrDefault(false)
        if (!same) throw SubtitleException("changed", "The subtitle file changed since the download – not deleted")
        Files.deleteIfExists(path)
        store.delete(id)
        changed(d.libraryId, path)
        return true
    }

    /** Writes through a temporary file in the same folder; existing subtitles are not overwritten. */
    private fun write(
        path: Path,
        content: ByteArray,
        video: Path,
    ) {
        if (Files.exists(path)) throw SubtitleException("exists", "Subtitles ${path.fileName} already exist")
        val temp = Files.createTempFile(path.parent, ".lumaframe-", ".part")
        try {
            Files.write(temp, content)
            // The temporary file has mode 600; the subtitles get the video's permissions (without execute)
            // so Jellyfin and Emby can read them too.
            runCatching {
                val perms = Files.getPosixFilePermissions(video) - EXECUTE
                Files.setPosixFilePermissions(temp, perms + PosixFilePermission.OWNER_READ + PosixFilePermission.OWNER_WRITE)
            }
            // A hard link instead of a move: on Linux a move silently overwrites an existing file, a link ends with an error.
            // The temporary file is then deleted in finally.
            linkOrMove(temp, path)
        } catch (_: FileAlreadyExistsException) {
            throw SubtitleException("exists", "Subtitles ${path.fileName} already exist")
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun changed(
        libraryId: Long,
        path: Path,
    ) {
        val roots =
            libraries()
                .firstOrNull { it.id == libraryId }
                ?.folders
                .orEmpty()
                .map { Path.of(it) }
        val top = roots.firstOrNull { path.startsWith(it) }?.let { root -> root.resolve(root.relativize(path).getName(0)) }
        onChanged(libraryId, listOfNotNull(top?.toString()))
    }

    private fun failed(
        provider: SubtitleProvider,
        what: EventText,
        e: Throwable,
    ): String {
        registry.call(provider, what) { throw e }
        return e.message ?: e.javaClass.simpleName
    }

    private fun fail(
        reason: String,
        message: String,
    ): Nothing = throw SubtitleException(reason, message)

    private companion object {
        val EXECUTE = setOf(PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_EXECUTE)
        val LANGUAGE = Regex("^[a-z]{2,3}(-[a-z]{2})?$")
        const val MAX_BYTES = 5 * 1024 * 1024
    }
}

/** A hard link [target] → [temp]; a file system without links (network, FUSE) gets a move after an existence check. */
private fun linkOrMove(
    temp: Path,
    target: Path,
) {
    val error = runCatching { Files.createLink(target, temp) }.exceptionOrNull() ?: return
    if (error is java.nio.file.FileAlreadyExistsException || Files.exists(target)) {
        throw java.nio.file.FileAlreadyExistsException(target.toString())
    }
    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE)
}
