/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.library.ScanService
import cz.klucon.lumaframe.server.library.renamer.MediaRenamer
import cz.klucon.lumaframe.server.storage.RenamePlan
import cz.klucon.lumaframe.server.storage.RenamePlanStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** A rename plan by templates. */
@Serializable
data class RenamePlanResponse(
    val id: Long,
    val libraryId: Long,
    /** planned | applied | partial | undone | discarded */
    val status: String,
    val createdAt: String,
    val appliedAt: String?,
    val undoneAt: String?,
    /** Operation counts by state: planned, blocked, done, skipped, failed, undone. */
    val counts: Map<String, Int>,
)

/** Applying / undoing only selected titles (one movie at a time); no body or null = the whole plan. */
@Serializable
data class RenameItemsRequest(
    val items: List<Long>? = null,
)

@Serializable
data class RenameOpResponse(
    val n: Int,
    val itemId: Long?,
    val title: String,
    /** file | folder */
    val kind: String,
    val source: String,
    val target: String,
    val reason: String?,
    /** planned | blocked | done | skipped | failed | undone */
    val status: String,
    val message: String?,
)

@Serializable
data class RenamePlanDetailResponse(
    val plan: RenamePlanResponse,
    val ops: List<RenameOpResponse>,
)

private fun RenamePlan.toResponse() =
    RenamePlanResponse(id, libraryId, status, createdAt.toString(), appliedAt?.toString(), undoneAt?.toString(), counts)

/**
 * Media manager → Renaming: a plan with a before → after preview, applied only at the administrator's request, a log of every
 * step and undo. After applying and undoing the library is rescanned.
 */
internal fun Route.renameRoutes(
    renamer: MediaRenamer,
    store: RenamePlanStore,
    scans: ScanService?,
    auth: AuthService,
) {
    post("/api/v1/admin/media-manager/libraries/{id}/rename-plans") {
        auth.requireAdmin(call) ?: return@post
        val library = call.parameters["id"]?.toLongOrNull() ?: return@post call.respond(HttpStatusCode.NotFound)
        val id = withContext(Dispatchers.IO) { renamer.plan(library) }
        call.respond(store.plan(id)!!.toResponse())
    }
    get("/api/v1/admin/media-manager/rename-plans") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(store.plans(RENAME_PLAN_LIMIT).map { it.toResponse() })
    }
    get("/api/v1/admin/media-manager/rename-plans/{id}") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val plan = call.parameters["id"]?.toLongOrNull()?.let(store::plan) ?: return@get call.renameNotFound()
        val ops =
            store.ops(plan.id).map {
                RenameOpResponse(it.n, it.itemId, it.title, it.kind, it.source, it.target, it.reason, it.status, it.message)
            }
        call.respond(RenamePlanDetailResponse(plan.toResponse(), ops))
    }
    post("/api/v1/admin/media-manager/rename-plans/{id}/apply") {
        auth.requireAdmin(call) ?: return@post
        val id = call.parameters["id"]?.toLongOrNull() ?: return@post call.renameNotFound()
        if (store.plan(id)?.status !=
            "planned"
        ) {
            return@post call.renameConflict("The plan can no longer be applied")
        }
        val items = runCatching { call.receive<RenameItemsRequest>() }.getOrNull()?.items?.toSet()
        withContext(Dispatchers.IO) { renamer.apply(id, items) }
        val plan = store.plan(id)!!
        scans?.request(plan.libraryId)
        call.respond(plan.toResponse())
    }
    post("/api/v1/admin/media-manager/rename-plans/{id}/undo") {
        auth.requireAdmin(call) ?: return@post
        val id = call.parameters["id"]?.toLongOrNull() ?: return@post call.renameNotFound()
        if (store.ops(id).none { it.status == "done" }) {
            return@post call.renameConflict("There is nothing to undo in the plan")
        }
        val items = runCatching { call.receive<RenameItemsRequest>() }.getOrNull()?.items?.toSet()
        withContext(Dispatchers.IO) { renamer.undo(id, items) }
        val plan = store.plan(id)!!
        scans?.request(plan.libraryId)
        call.respond(plan.toResponse())
    }
    delete("/api/v1/admin/media-manager/rename-plans/{id}") {
        auth.requireAdmin(call) ?: return@delete
        val plan =
            call.parameters["id"]
                ?.toLongOrNull()
                ?.let(store::plan)
                ?.takeIf { it.status == "planned" }
                ?: return@delete call.renameConflict("Only an unapplied plan can be discarded")
        store.setStatus(plan.id, "discarded")
        call.respond(HttpStatusCode.NoContent)
    }
}

private suspend fun io.ktor.server.application.ApplicationCall.renameConflict(message: String) =
    respondProblem(HttpStatusCode.Conflict, "conflict", message, "rename-plan")

private suspend fun io.ktor.server.application.ApplicationCall.renameNotFound() =
    respondProblem(HttpStatusCode.NotFound, "not-found", "The rename plan does not exist", "rename-plan")

private const val RENAME_PLAN_LIMIT = 30
