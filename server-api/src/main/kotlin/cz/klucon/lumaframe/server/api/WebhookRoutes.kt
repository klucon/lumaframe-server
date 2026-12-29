/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.storage.Webhook
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.net.URI

@Serializable
data class WebhookResponse(
    val id: Long,
    val name: String,
    val url: String,
    /** For checking the signature on the receiving side (X-Lumaframe-Signature). */
    val secret: String,
    val events: List<String>,
    val enabled: Boolean,
    val lastAt: String?,
    /** HTTP status of the last delivery; null = no answer or no delivery yet. */
    val lastStatus: Int?,
    val lastError: String?,
)

@Serializable
data class WebhookRequest(
    val name: String,
    val url: String,
    val events: List<String>,
    val enabled: Boolean = true,
)

@Serializable
data class WebhookListResponse(
    val webhooks: List<WebhookResponse>,
    /** Events a target can subscribe to. */
    val events: List<String>,
)

@Serializable
data class WebhookTestResponse(
    val ok: Boolean,
    val status: Int?,
    val error: String?,
)

private fun Webhook.toResponse() = WebhookResponse(id, name, url, secret, events, enabled, lastAt?.toString(), lastStatus, lastError)

/** Admin → Webhooks: targets for Home Assistant, n8n and other systems. */
internal fun Route.webhookRoutes(
    webhooks: WebhookService,
    auth: AuthService,
) {
    val store = webhooks.store
    get("/api/v1/admin/webhooks") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(WebhookListResponse(store.list().map { it.toResponse() }, WebhookEvents.ALL))
    }
    post("/api/v1/admin/webhooks") {
        auth.requireAdmin(call) ?: return@post
        val body = call.validWebhook() ?: return@post
        call.respond(
            HttpStatusCode.Created,
            store.create(body.name.trim(), body.url.trim(), body.events.distinct(), body.enabled).toResponse(),
        )
    }
    put("/api/v1/admin/webhooks/{id}") {
        auth.requireAdmin(call) ?: return@put
        val id = call.parameters["id"]?.toLongOrNull() ?: return@put call.respond(HttpStatusCode.NotFound)
        val body = call.validWebhook() ?: return@put
        if (store.update(id, body.name.trim(), body.url.trim(), body.events.distinct(), body.enabled)) {
            call.respond(store.get(id)!!.toResponse())
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The webhook does not exist", "webhook")
        }
    }
    webhookActionRoutes(webhooks, auth)
}

/** Deleting, a new secret and a test delivery. */
private fun Route.webhookActionRoutes(
    webhooks: WebhookService,
    auth: AuthService,
) {
    val store = webhooks.store
    delete("/api/v1/admin/webhooks/{id}") {
        auth.requireAdmin(call) ?: return@delete
        val id = call.parameters["id"]?.toLongOrNull()
        if (id != null && store.delete(id)) call.respond(HttpStatusCode.NoContent) else call.respond(HttpStatusCode.NotFound)
    }
    post("/api/v1/admin/webhooks/{id}/secret") {
        auth.requireAdmin(call) ?: return@post
        val id = call.parameters["id"]?.toLongOrNull()
        if (id != null && store.rotateSecret(id)) call.respond(store.get(id)!!.toResponse()) else call.respond(HttpStatusCode.NotFound)
    }
    post("/api/v1/admin/webhooks/{id}/test") {
        auth.requireAdmin(call) ?: return@post
        val hook = call.parameters["id"]?.toLongOrNull()?.let(store::get) ?: return@post call.respond(HttpStatusCode.NotFound)
        val (status, error) = withContext(Dispatchers.IO) { webhooks.dispatcher.test(hook) }
        call.respond(WebhookTestResponse(error == null, status, error))
    }
}

/** The request body when it is valid; otherwise answers with a problem and returns null. */
private suspend fun ApplicationCall.validWebhook(): WebhookRequest? {
    val body = receiveOrNull<WebhookRequest>() ?: return null
    val url = runCatching { URI(body.url.trim()) }.getOrNull()
    val problem =
        when {
            body.name.isBlank() || body.name.trim().length > MAX_NAME_LENGTH -> "webhook-name"
            url == null || url.scheme !in setOf("http", "https") || url.host.isNullOrBlank() -> "webhook-url"
            body.events.isEmpty() || body.events.any { it !in WebhookEvents.ALL } -> "webhook-events"
            else -> null
        }
    if (problem != null) respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Invalid webhook ($problem)", problem)
    return body.takeIf { problem == null }
}

private const val MAX_NAME_LENGTH = 80
