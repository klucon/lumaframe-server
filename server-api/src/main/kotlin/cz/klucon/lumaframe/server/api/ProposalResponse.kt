/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.extensions.LibraryCheck
import cz.klucon.lumaframe.server.library.ScanService
import cz.klucon.lumaframe.server.library.renamer.MediaRenamer
import cz.klucon.lumaframe.server.library.writer.WriteProposals
import cz.klucon.lumaframe.server.storage.RenamePlanStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** A proposal operation: a rename, an NFO write or adding an image for a title from the Media check. */
@Serializable
data class ProposalOpResponse(
    val planId: Long,
    val libraryId: Long,
    val n: Int,
    /** The operation's item (for an episode NFO the episode). */
    val itemId: Long?,
    /** The title (movie, series) the proposal belongs to – it is accepted and rejected by it. */
    val rootId: Long?,
    val title: String,
    /** rename | nfo | image */
    val proposal: String,
    /** rename: file | folder; nfo / image: create | update */
    val kind: String,
    /** Rename: the original path; otherwise null. */
    val source: String?,
    /** The target path (new name, written file). */
    val target: String,
    /** The rename reason or the changed NFO fields / image kind. */
    val reason: String?,
    /** planned | blocked | done | skipped | failed | undone | rejected */
    val status: String,
    val message: String?,
)

/** A library check finding for a title – without a fix proposal (year mismatch, duplicate …), it can be ignored. */
@Serializable
data class ProposalFindingResponse(
    val libraryId: Long,
    val rootId: Long?,
    val title: String?,
    val code: String,
    val key: String,
    val detail: String?,
    val path: String?,
)

@Serializable
data class ProposalsResponse(
    /** Time of the last Media check; null = not run yet. */
    val lastCheck: String?,
    val ops: List<ProposalOpResponse>,
    val findings: List<ProposalFindingResponse>,
)

@Serializable
data class ProposalCheckResponse(
    /** The number of titles with a new proposal. */
    val titles: Int,
)

@Serializable
data class ProposalTarget(
    val planId: Long,
    /** The title (rootId). */
    val itemId: Long,
    /** A proposal part: rename | nfo | poster | fanart | logo (write = the title's NFO and images). */
    val proposal: String = "rename",
)

@Serializable
data class ProposalActionRequest(
    val items: List<ProposalTarget>,
)

/** Operation states by the Proposals / Applied / Rejected tab. */
private val STATES =
    mapOf(
        "open" to listOf("planned", "blocked", "failed", "skipped"),
        "done" to listOf("done"),
        "rejected" to listOf("rejected"),
    )

/** A check finding → the proposal part that fixes it; the finding is hidden only for a title that really has such a proposal. */
private val COVERED = mapOf("missing-poster" to "poster", "missing-fanart" to "fanart", "missing-nfo" to "nfo", "non-canonical" to "rename")

/** The Proposals context: renaming, writing NFO files and images, the library check. */
class ProposalContext(
    val renamer: MediaRenamer,
    val store: RenamePlanStore,
    val writes: WriteProposals?,
    val check: LibraryCheck?,
)

/**
 * Media manager → Proposals: proposals from the scheduled Media check per title – renaming, NFO, images
 * (Accept / Reject / Undo / Offer again) and check findings (ignore). After applying, a library scan.
 */
internal fun Route.proposalRoutes(
    ctx: ProposalContext,
    scans: ScanService?,
    auth: AuthService,
) {
    get("/api/v1/admin/media-manager/proposals") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val library = call.request.queryParameters["library"]?.toLongOrNull()
        val state = call.request.queryParameters["state"] ?: "open"
        val states = STATES[state] ?: return@get call.respond(HttpStatusCode.BadRequest)
        val result = withContext(Dispatchers.IO) { proposals(ctx, library, state, states) }
        call.respond(result)
    }
    post("/api/v1/admin/media-manager/proposals/check") {
        auth.requireAdmin(call) ?: return@post
        val titles = withContext(Dispatchers.IO) { ctx.renamer.checkAll() + (ctx.writes?.checkAll() ?: 0) }
        call.respond(ProposalCheckResponse(titles))
    }
    post("/api/v1/admin/media-manager/proposals/{action}") {
        auth.requireAdmin(call) ?: return@post
        val action = call.parameters["action"]
        val body = runCatching { call.receive<ProposalActionRequest>() }.getOrNull()
        if (body == null || action !in setOf("accept", "reject", "restore", "undo")) {
            return@post call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Invalid proposal action", "proposal")
        }
        val libraries = withContext(Dispatchers.IO) { proposalAction(ctx, action!!, body.items) }
        if (action == "accept" || action == "undo") libraries.forEach { scans?.request(it) }
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun proposals(
    ctx: ProposalContext,
    library: Long?,
    state: String,
    states: List<String>,
): ProposalsResponse {
    val renames =
        ctx.store.proposals.proposalOps(library, states).map { (plan, lib, o) ->
            ProposalOpResponse(
                plan,
                lib,
                o.n,
                o.itemId,
                o.itemId,
                o.title,
                "rename",
                o.kind,
                o.source,
                o.target,
                o.reason,
                o.status,
                o.message,
            )
        }
    val writes =
        ctx.store.proposals.writeOps(library, states).map { w ->
            ProposalOpResponse(
                w.planId,
                w.libraryId,
                w.n,
                w.itemId,
                w.rootId,
                w.rootTitle,
                w.kind,
                w.action,
                null,
                w.path,
                w.changes,
                w.status,
                w.message,
            )
        }
    // Proposal parts per title (rename, nfo, poster …) – findings the proposal fixes are hidden by them.
    val parts =
        (renames + writes)
            .mapNotNull { o ->
                o.rootId?.let {
                    it to
                        if (o.proposal ==
                            "image"
                        ) {
                            o.reason.orEmpty()
                        } else {
                            o.proposal
                        }
                }
            }.toSet()
    val findings = if (state == "open") findings(ctx, library, parts) else emptyList()
    return ProposalsResponse(
        ctx.store.proposals
            .lastCheck()
            ?.toString(),
        renames + writes,
        findings,
    )
}

/** Library check findings without a fix proposal and without ignored ones, per title (episode → series). */
private fun findings(
    ctx: ProposalContext,
    library: Long?,
    parts: Set<Pair<Long, String>>,
): List<ProposalFindingResponse> {
    val check = ctx.check ?: return emptyList()
    val libraries = library?.let(::listOf) ?: ctx.store.proposals.checkedLibraries()
    val found =
        libraries.flatMap { lib ->
            check
                .run(lib)
                ?.findings
                .orEmpty()
                .filter { (_, ignored) -> !ignored }
                .map { (f, _) -> lib to f }
        }
    val roots = ctx.store.proposals.roots(found.mapNotNull { it.second.itemId })
    return found
        .map { (lib, f) -> ProposalFindingResponse(lib, f.itemId?.let { roots[it] ?: it }, f.title, f.code, f.key, f.detail, f.path) }
        .filterNot { f -> COVERED[f.code]?.let { part -> f.rootId?.let { (it to part) in parts } } == true }
}

/** Runs the proposal action per plan; returns the libraries it concerned. */
private fun proposalAction(
    ctx: ProposalContext,
    action: String,
    targets: List<ProposalTarget>,
): Set<Long> {
    val libraries = mutableSetOf<Long>()
    targets.groupBy { it.planId to it.proposal }.forEach { (key, items) ->
        val (plan, proposal) = key
        val ids = items.map { it.itemId }.toSet()
        if (proposal == "rename") {
            when (action) {
                "accept" -> ctx.renamer.apply(plan, ids)
                "reject" -> ctx.renamer.reject(plan, ids)
                "restore" -> ctx.renamer.reject(plan, ids, restore = true)
                else -> ctx.renamer.undo(plan, ids)
            }
            ctx.store.plan(plan)?.let { libraries += it.libraryId }
        } else {
            ctx.writes?.let { w ->
                val part = proposal.takeUnless { it == "write" }
                when (action) {
                    "accept" -> w.apply(plan, ids, part)
                    "reject" -> w.reject(plan, ids, part)
                    "restore" -> w.reject(plan, ids, part, restore = true)
                    else -> w.undo(plan, ids, part)
                }
                w.libraryOf(plan)?.let { libraries += it }
            }
        }
    }
    return libraries
}
