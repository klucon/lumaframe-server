/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library.writer

import cz.klucon.lumaframe.server.storage.ProposalStore
import cz.klucon.lumaframe.server.storage.WriteOp
import cz.klucon.lumaframe.server.storage.WritePlanStore
import java.nio.file.Path
import java.security.MessageDigest

/**
 * NFO and image proposals from the media check: an automatic write plan for the library; accept, undo and reject
 * per title (series = including the NFO files of its episodes). The writing itself is done by [MediaWriter] (backup, temporary
 * file, never overwrites an image or a file changed since planning).
 */
class WriteProposals(
    private val writer: MediaWriter,
    private val store: WritePlanStore,
    private val proposals: ProposalStore,
    private val backupRoot: Path,
) {
    /** New media check proposals for all libraries. */
    fun checkAll(): Int = proposals.checkedLibraries().sumOf(::check)

    /** The library of a write plan. */
    fun libraryOf(planId: Long): Long? = store.plan(planId)?.libraryId

    /** New proposals for the library; returns the number of titles with a proposal (without identical rejected ones). */
    fun check(libraryId: Long): Int {
        proposals.autoWritePlans(libraryId).forEach { old ->
            proposals.setWriteOpStatus(old, null, "planned", "stale")
            proposals.setWriteOpStatus(old, null, "rejected", "stale")
            updateStatus(old)
        }
        val ops = writer.ops(libraryId, WriteOptions())
        if (ops.isEmpty()) return 0
        val id = store.create(libraryId, OPTIONS, ops, auto = true)
        val roots = proposals.roots(ops.mapNotNull { it.itemId })
        val rejected = proposals.writeRejections()
        val open = mutableSetOf<Long?>()
        ops.groupBy { (roots[it.itemId] ?: it.itemId) to part(it) }.forEach { (key, own) ->
            val (root, part) = key
            if (root != null && rejected[root to part] == fingerprint(own)) {
                proposals.setWriteOpStatus(id, own.map { it.n }, "planned", "rejected", byOp = true)
            } else {
                open += root
            }
        }
        updateStatus(id)
        return open.size
    }

    /**
     * Applies the part [part] (nfo | poster | fanart | logo; null = all) of the proposals of titles [roots]; returns the number
     * of written files. Writes and undos one at a time only – concurrency would overwrite a finished operation and
     * destroy the backup for undo.
     */
    @Synchronized
    fun apply(
        planId: Long,
        roots: Set<Long>,
        part: String? = null,
    ): Int {
        val dir = backupRoot.resolve("plan-$planId")
        var done = 0
        for (op in own(planId, roots, part, withContent = true).filter { it.status == "planned" }) {
            val result =
                runCatching { writer.applyOp(op, dir) }.getOrElse {
                    MediaWriter.Result(
                        "failed",
                        it.message ?: it.javaClass.simpleName,
                    )
                }
            store.opResult(planId, op.n, result.status, result.message, result.afterSha, result.backup)
            if (result.status == "done") done++
        }
        updateStatus(planId)
        return done
    }

    /** Undoes the write of titles [roots]: restores backups, deletes created files (only those unchanged since writing). */
    @Synchronized
    fun undo(
        planId: Long,
        roots: Set<Long>,
        part: String? = null,
    ): Int {
        var undone = 0
        for (op in own(planId, roots, part).filter { it.status == "done" }.asReversed()) {
            val result = runCatching { writer.undoOp(op) }.getOrElse { MediaWriter.Result("failed", it.message ?: it.javaClass.simpleName) }
            // an operation that was not undone stays applied, the undo can be repeated
            store.opResult(planId, op.n, if (result.status == "failed") "done" else result.status, result.message)
            if (result.status == "undone") undone++
        }
        updateStatus(planId)
        return undone
    }

    /**
     * Rejects the part [part] of the proposals of titles (remembers the fingerprint, the same part is not offered again), or offers it
     * again ([restore]). The other parts of the title stay in the proposals.
     */
    fun reject(
        planId: Long,
        roots: Set<Long>,
        part: String? = null,
        restore: Boolean = false,
    ) {
        val from = if (restore) "rejected" else "planned"
        val ops = own(planId, roots, part, withContent = true).filter { it.status == from }
        val rootOf = proposals.roots(ops.mapNotNull { it.itemId })
        ops.groupBy { (rootOf[it.itemId] ?: it.itemId) to part(it) }.forEach { (key, own) ->
            val (root, p) = key
            if (root != null) proposals.setWriteRejection(root, p, if (restore) null else fingerprint(own))
        }
        proposals.setWriteOpStatus(planId, ops.map { it.n }, from, if (restore) "planned" else "rejected", byOp = true)
        updateStatus(planId)
    }

    /** Plan operations belonging to the titles [roots] and the part [part] (null = all). */
    private fun own(
        planId: Long,
        roots: Set<Long>,
        part: String?,
        withContent: Boolean = false,
    ): List<WriteOp> {
        val ops = store.ops(planId, withContent)
        val rootOf = proposals.roots(ops.mapNotNull { it.itemId })
        return ops.filter { (rootOf[it.itemId] ?: it.itemId) in roots && (part == null || part(it) == part) }
    }

    /** Part of a proposal: nfo, or an image kind (poster, fanart, logo). */
    private fun part(op: WriteOp) = if (op.kind == "nfo") "nfo" else op.changes ?: "image"

    private fun updateStatus(planId: Long) {
        val states = store.ops(planId).map { it.status }.filter { it !in setOf("rejected", "stale") }
        val status =
            when {
                states.isEmpty() -> "planned"
                "planned" in states -> "planned"
                "done" !in states && "undone" in states -> "undone"
                states.all { it == "done" } -> "applied"
                else -> "partial"
            }
        proposals.setWriteStatus(planId, status)
    }

    private fun fingerprint(ops: List<WriteOp>): String {
        val text =
            ops.sortedBy { it.path }.joinToString("\n") {
                // path, kind and changed fields (for an image the source) – not the NFO content, which contains changing data
                it.kind + "|" + it.path + "|" + it.changes.orEmpty() + "|" + it.source.orEmpty()
            }
        return sha(text)
    }

    private fun sha(text: String) =
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val OPTIONS = """{"nfo":true,"images":true,"auto":true}"""
    }
}
