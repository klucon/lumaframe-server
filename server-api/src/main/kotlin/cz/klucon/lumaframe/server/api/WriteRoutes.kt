/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.library.ScanService
import cz.klucon.lumaframe.server.library.writer.MediaWriter
import cz.klucon.lumaframe.server.library.writer.WriteOptions
import cz.klucon.lumaframe.server.storage.WritePlan
import cz.klucon.lumaframe.server.storage.WritePlanStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class WritePlanRequest(
    val nfo: Boolean = true,
    val images: Boolean = true,
)

@Serializable
data class WritePlanResponse(
    val id: Long,
    val libraryId: Long,
    /** planned | applied | undone | discarded */
    val status: String,
    val nfo: Boolean,
    val images: Boolean,
    val createdAt: String,
    val appliedAt: String?,
    val undoneAt: String?,
    /** Operation counts: nfo-create, nfo-update, image-create and the states planned, done, skipped, failed, undone. */
    val counts: Map<String, Int>,
)

@Serializable
data class WriteOpResponse(
    val n: Int,
    val itemId: Long?,
    val title: String,
    /** nfo | image */
    val kind: String,
    /** create | update */
    val action: String,
    val path: String,
    /** Changed NFO fields (comma-separated) or the image kind. */
    val changes: String?,
    /** planned | done | skipped | failed | undone */
    val status: String,
    val message: String?,
)

@Serializable
data class WritePlanDetailResponse(
    val plan: WritePlanResponse,
    val ops: List<WriteOpResponse>,
)

@Serializable
data class WritePreviewResponse(
    /** The current file content (null = the file does not exist yet). */
    val before: String?,
    /** The new content. */
    val after: String?,
)

/** The Media manager: writing NFO files and images – plan, preview, applying with a backup, log, undo. */
internal fun Route.writeRoutes(
    writer: MediaWriter,
    store: WritePlanStore,
    scans: ScanService?,
    auth: AuthService,
) {
    post("/api/v1/admin/media-manager/libraries/{id}/write-plans") {
        auth.requireAdmin(call) ?: return@post
        val library = call.parameters["id"]?.toLongOrNull() ?: return@post call.respond(HttpStatusCode.NotFound)
        val body = call.receiveOrNull<WritePlanRequest>() ?: return@post
        val id = withContext(Dispatchers.IO) { writer.plan(library, WriteOptions(body.nfo, body.images)) }
        call.respond(store.plan(id)!!.toResponse())
    }
    get("/api/v1/admin/media-manager/write-plans") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val library = call.request.queryParameters["library"]?.toLongOrNull()
        call.respond(store.plans(library, PLAN_LIMIT).map { it.toResponse() })
    }
    get("/api/v1/admin/media-manager/write-plans/{id}") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val plan = call.parameters["id"]?.toLongOrNull()?.let(store::plan) ?: return@get call.planNotFound()
        val ops =
            store.ops(plan.id).map {
                WriteOpResponse(it.n, it.itemId, it.title, it.kind, it.action, it.path, it.changes, it.status, it.message)
            }
        call.respond(WritePlanDetailResponse(plan.toResponse(), ops))
    }
    get("/api/v1/admin/media-manager/write-plans/{id}/ops/{n}") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()
        val n = call.parameters["n"]?.toIntOrNull()
        val preview = if (id == null || n == null) null else withContext(Dispatchers.IO) { writer.preview(id, n) }
        if (preview == null) return@get call.planNotFound()
        call.respond(WritePreviewResponse(preview.first, preview.second))
    }
    planActions(writer, scans, auth)
}

/** Applying, undoing and discarding a plan; after applying and undoing the library is rescanned. */
private fun Route.planActions(
    writer: MediaWriter,
    scans: ScanService?,
    auth: AuthService,
) {
    post("/api/v1/admin/media-manager/write-plans/{id}/apply") {
        auth.requireAdmin(call) ?: return@post
        val plan = call.parameters["id"]?.toLongOrNull()?.let { withContext(Dispatchers.IO) { writer.apply(it) } }
        if (plan ==
            null
        ) {
            return@post call.respondProblem(HttpStatusCode.Conflict, "conflict", "The plan can no longer be applied", "write-plan")
        }
        scans?.request(plan.libraryId)
        call.respond(plan.toResponse())
    }
    post("/api/v1/admin/media-manager/write-plans/{id}/undo") {
        auth.requireAdmin(call) ?: return@post
        val plan = call.parameters["id"]?.toLongOrNull()?.let { withContext(Dispatchers.IO) { writer.undo(it) } }
        if (plan == null) return@post call.respondProblem(HttpStatusCode.Conflict, "conflict", "The plan cannot be undone", "write-plan")
        scans?.request(plan.libraryId)
        call.respond(plan.toResponse())
    }
    delete("/api/v1/admin/media-manager/write-plans/{id}") {
        auth.requireAdmin(call) ?: return@delete
        val ok = call.parameters["id"]?.toLongOrNull()?.let(writer::discard) == true
        if (ok) {
            call.respond(
                HttpStatusCode.NoContent,
            )
        } else {
            call.respondProblem(HttpStatusCode.Conflict, "conflict", "The plan cannot be discarded", "write-plan")
        }
    }
}

private suspend fun ApplicationCall.planNotFound() =
    respondProblem(HttpStatusCode.NotFound, "not-found", "The plan does not exist", "write-plan")

private fun WritePlan.toResponse(): WritePlanResponse {
    // jsonb::text returns spaces after the colon (`"nfo": true`)
    val nfo = Regex(""""nfo":\s*true""").containsMatchIn(options)
    val images = Regex(""""images":\s*true""").containsMatchIn(options)
    return WritePlanResponse(id, libraryId, status, nfo, images, createdAt.toString(), appliedAt?.toString(), undoneAt?.toString(), counts)
}

private const val PLAN_LIMIT = 50
