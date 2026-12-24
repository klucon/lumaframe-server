/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.extensions.external.AddonUpdateStatus
import cz.klucon.lumaframe.server.extensions.external.AddonUpdates
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class AddonUpdateResponse(
    val id: String,
    val name: String,
    val installed: String,
    val available: String,
    val sourceId: Long,
    /** Consent to the new version's permissions for a manual installation (`POST …/extension-catalog/{source}/{id}/install`). */
    val consent: String,
    /** The new version changes permissions – it is not installed automatically. */
    val needsConsent: Boolean,
)

@Serializable
data class AddonUpdatesResponse(
    val autoUpdate: Boolean,
    val lastCheck: String?,
    val updates: List<AddonUpdateResponse>,
    /** Add-ons updated by the check just run. */
    val updated: List<String>,
)

@Serializable
data class AddonUpdateSettingsRequest(
    val autoUpdate: Boolean,
)

/** Add-on updates from the catalog – administrators only. */
internal fun Route.addonUpdateRoutes(
    updates: AddonUpdates,
    auth: AuthService,
) {
    get("/api/v1/admin/extension-updates") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(withContext(Dispatchers.IO) { updates.status() }.toResponse())
    }
    put("/api/v1/admin/extension-updates") {
        auth.requireAdmin(call) ?: return@put
        val body = call.receiveOrNull<AddonUpdateSettingsRequest>() ?: return@put
        updates.setAutoUpdate(body.autoUpdate)
        call.respond(withContext(Dispatchers.IO) { updates.status() }.toResponse())
    }
    post("/api/v1/admin/extension-updates/check") {
        auth.requireAdmin(call) ?: return@post
        call.respond(withContext(Dispatchers.IO) { updates.check() }.toResponse())
    }
}

private fun AddonUpdateStatus.toResponse() =
    AddonUpdatesResponse(
        autoUpdate,
        lastCheck?.toString(),
        updates.map {
            AddonUpdateResponse(
                it.id,
                it.name,
                it.installed,
                it.available,
                it.sourceId,
                it.consent,
                it.needsConsent,
            )
        },
        updated,
    )
