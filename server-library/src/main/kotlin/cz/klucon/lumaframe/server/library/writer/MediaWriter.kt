/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library.writer

import cz.klucon.lumaframe.server.storage.CatalogQueries
import cz.klucon.lumaframe.server.storage.WriteOp
import cz.klucon.lumaframe.server.storage.WritePlan
import cz.klucon.lumaframe.server.storage.WritePlanStore
import cz.klucon.lumaframe.server.storage.WriteTarget
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** What is to be written. */
data class WriteOptions(
    val nfo: Boolean = true,
    val images: Boolean = true,
)

/**
 * Writing NFO files and images next to the media: a plan with a preview → apply with a backup of every overwritten
 * file → log → undo. A file that changed since planning (or since writing) – for example
 * by tinyMediaManager – is neither overwritten nor restored. Existing images are never overwritten.
 */
class MediaWriter(
    private val catalog: CatalogQueries,
    private val store: WritePlanStore,
    private val backupRoot: Path,
) {
    private val log = LoggerFactory.getLogger(MediaWriter::class.java)

    /** Creates a plan for the library; returns the plan id (the plan may be empty = nothing to write). */
    fun plan(
        libraryId: Long,
        options: WriteOptions,
    ): Long = store.create(libraryId, """{"nfo":${options.nfo},"images":${options.images}}""", ops(libraryId, options))

    /** Write operations for the library (the plan and automatic proposals). */
    fun ops(
        libraryId: Long,
        options: WriteOptions,
    ): List<WriteOp> {
        val ops = mutableListOf<WriteOp>()
        for (t in store.targets(libraryId)) {
            val detail = catalog.detail(t.itemId) ?: continue
            if (options.nfo) nfoOps(t, detail).forEach { ops += it.copy(n = ops.size + 1) }
            if (options.images) imageOps(t, detail.summary.title).forEach { ops += it.copy(n = ops.size + 1) }
        }
        return ops
    }

    private fun nfoOps(
        t: WriteTarget,
        d: cz.klucon.lumaframe.server.storage.ItemDetail,
    ): List<WriteOp> {
        val values = NfoValuesOf.of(d)
        val root = ROOTS.getValue(t.kind)
        val (existing, created) = nfoPaths(t)
        val targets = existing.ifEmpty { if (NfoValuesOf.worthCreating(d)) created else emptyList() }
        return targets.mapNotNull { path ->
            val bytes = if (Files.exists(path)) Files.readAllBytes(path) else null
            val merged =
                runCatching { NfoMerge.merge(bytes?.toString(Charsets.UTF_8), root, values) }
                    .onFailure { log.info("Cannot process NFO {}: {}", path, it.message) }
                    .getOrNull()
            merged?.let {
                WriteOp(
                    0,
                    t.itemId,
                    d.summary.title,
                    "nfo",
                    if (bytes == null) "create" else "update",
                    path.toString(),
                    it.changes.joinToString(","),
                    content = it.text,
                    beforeSha = bytes?.let(::sha),
                )
            }
        }
    }

    /** (existing NFO, NFO to create) according to the library convention (Kodi / tinyMediaManager). */
    private fun nfoPaths(t: WriteTarget): Pair<List<Path>, List<Path>> {
        val first = t.files.firstOrNull()?.let(Path::of)
        return when (t.kind) {
            "series" -> Path.of(t.path, "tvshow.nfo").let { listOfNotNull(it.takeIf(Files::exists)) to listOf(it) }
            "episode" ->
                first?.resolveSibling(stem(first) + ".nfo")?.let { listOfNotNull(it.takeIf(Files::exists)) to listOf(it) }
                    ?: (emptyList<Path>() to emptyList())
            else -> {
                val folder = first?.parent ?: return emptyList<Path>() to emptyList()
                val owns = Path.of(t.path) == folder
                val own =
                    t.files.map { folder.resolve(stem(Path.of(it)) + ".nfo") }.distinct() +
                        listOfNotNull(folder.resolve("movie.nfo").takeIf { owns })
                own.filter(Files::exists) to listOfNotNull(own.first(), folder.resolve("movie.nfo").takeIf { owns })
            }
        }
    }

    /** Images from add-ons only where the folder lacks them; an existing file is never overwritten. */
    private fun imageOps(
        t: WriteTarget,
        title: String,
    ): List<WriteOp> {
        if (t.kind == "episode") return emptyList()
        val first = t.files.firstOrNull()?.let(Path::of)
        return IMAGES.mapNotNull { (kind, suffix, present) ->
            val source = t.remote[kind]?.takeIf { present.none(t.localImages::contains) }
            val ext = source?.substringAfterLast('.', "jpg")
            val target =
                when {
                    source == null -> null
                    t.kind == "series" -> Path.of(t.path, "$suffix.$ext")
                    first != null -> first.resolveSibling("${stem(first)}-$suffix.$ext")
                    else -> null
                }
            target?.takeIf { source != null && !Files.exists(it) && Files.exists(Path.of(source)) }?.let {
                WriteOp(0, t.itemId, title, "image", "create", it.toString(), kind, source = source)
            }
        }
    }

    /** Applies the plan: backup → write through a temporary file. Returns the plan after applying; null = cannot be applied. */
    fun apply(planId: Long): WritePlan? {
        if (!store.setStatus(planId, "planned", "applied")) return null
        val dir = backupRoot.resolve("plan-$planId")
        for (op in store.ops(planId, withContent = true)) {
            val result = runCatching { applyOp(op, dir) }.getOrElse { Result("failed", it.message ?: it.javaClass.simpleName) }
            store.opResult(planId, op.n, result.status, result.message, result.afterSha, result.backup)
        }
        log.info("Write plan {} applied", planId)
        return store.plan(planId)
    }

    class Result(
        val status: String,
        val message: String?,
        val afterSha: String? = null,
        val backup: String? = null,
    )

    fun applyOp(
        op: WriteOp,
        dir: Path,
    ): Result {
        val path = Path.of(op.path)
        val current = if (Files.exists(path)) sha(Files.readAllBytes(path)) else null
        if (current != op.beforeSha) return Result("skipped", CHANGED)
        val bytes = if (op.kind == "nfo") op.content!!.toByteArray(Charsets.UTF_8) else Files.readAllBytes(Path.of(op.source!!))
        val backup =
            if (current != null) {
                Files.createDirectories(dir)
                dir.resolve("${op.n}-${path.fileName}").also { Files.copy(path, it, StandardCopyOption.REPLACE_EXISTING) }.toString()
            } else {
                null
            }
        write(path, bytes)
        return Result("done", null, sha(bytes), backup)
    }

    /** Undoes an applied plan: restores the backups and deletes created files that have not changed since writing. */
    fun undo(planId: Long): WritePlan? {
        if (!store.setStatus(planId, "applied", "undone")) return null
        var failed = false
        for (op in store.ops(planId).filter { it.status == "done" }.reversed()) {
            val result = runCatching { undoOp(op) }.getOrElse { Result("failed", it.message ?: it.javaClass.simpleName) }
            // An operation that was not undone stays applied and the plan "applied" – the undo can be repeated.
            if (result.status == "failed") failed = true
            store.opResult(planId, op.n, if (result.status == "failed") "done" else result.status, result.message)
        }
        if (failed) store.setStatus(planId, "undone", "applied")
        log.info("Write plan {} undone", planId)
        return store.plan(planId)
    }

    fun undoOp(op: WriteOp): Result {
        val path = Path.of(op.path)
        val current = if (Files.exists(path)) sha(Files.readAllBytes(path)) else null
        return when {
            current != op.afterSha -> Result("done", CHANGED_SINCE)
            op.backup != null -> {
                write(path, Files.readAllBytes(Path.of(op.backup)))
                Result("undone", null)
            }
            else -> {
                Files.deleteIfExists(path)
                Result("undone", null)
            }
        }
    }

    /** Preview of an NFO operation: (current file content, new content). */
    fun preview(
        planId: Long,
        n: Int,
    ): Pair<String?, String?>? {
        val op = store.ops(planId, withContent = true).firstOrNull { it.n == n } ?: return null
        val path = Path.of(op.path)
        val before = if (op.kind == "nfo" && Files.exists(path)) Files.readString(path) else null
        return before to op.content
    }

    fun discard(planId: Long): Boolean = store.setStatus(planId, "planned", "discarded")

    /** Writes through a temporary file in the same folder and a move (the file is never left half-written). */
    private fun write(
        path: Path,
        bytes: ByteArray,
    ) {
        val tmp = path.resolveSibling(".${path.fileName}.lumaframe-tmp")
        Files.write(tmp, bytes)
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun stem(p: Path) = p.fileName.toString().substringBeforeLast('.')

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val CHANGED = "The file changed since planning – not overwritten"
        const val CHANGED_SINCE = "The file changed since writing – not restored"
        val ROOTS = mapOf("movie" to "movie", "series" to "tvshow", "episode" to "episodedetails")

        /** kind from the add-on, name suffix, kinds in the folder that already stand in for it */
        val IMAGES =
            listOf(
                Triple("poster", "poster", listOf("poster")),
                Triple("fanart", "fanart", listOf("fanart", "landscape")),
                Triple("logo", "clearlogo", listOf("logo")),
            )
    }
}
