/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.extensions.CatalogSource
import cz.klucon.lumaframe.server.extensions.ExtensionCatalogs
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.InvalidExtensionException
import cz.klucon.lumaframe.server.extensions.external.InstalledAddons
import cz.klucon.lumaframe.server.extensions.external.newerVersion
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
data class ExtensionSourceResponse(
    val id: Long,
    val url: String,
    /** The catalog name from the source; null = not downloaded yet. */
    val name: String?,
    val fetchedAt: String?,
    /** The error of the last download (the last valid content stays). */
    val error: String?,
    /** The number of add-ons in the catalog. */
    val extensions: Int,
    /** The official catalog built into the server; it cannot be removed. */
    val builtIn: Boolean = false,
)

@Serializable
data class ExtensionSourceRequest(
    val url: String,
)

/** An add-on from an external source. */
@Serializable
data class CatalogExtensionResponse(
    val sourceId: Long,
    val sourceName: String,
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val homepage: String?,
    val license: String,
    val icon: String,
    val description: Map<String, String>,
    val points: List<String>,
    val libraryTypes: List<String>,
    val changelog: List<ExtensionChangelogResponse>,
    /** The version of the same add-on that is on the server; null = not installed. */
    val installedVersion: String?,
    val installable: Boolean,
    /** The hash of the signed manifest whose permissions the administrator confirms. */
    val installConsent: String?,
    val installProblem: String?,
    /** Permission: live TV streams from any public address. */
    val publicStreams: Boolean = false,
    /** The logo of an installed add-on; an add-on that is not installed has none yet. */
    val logo: String? = null,
    /** Extra permissions the administrator confirms: `tool:<name>`, `folders`, `resources`, `wildcard-domains`. */
    val permissions: List<String> = emptyList(),
)

@Serializable
private data class InstallAddonRequest(
    val consent: String,
)

@Serializable
private data class InstalledAddonResponse(
    val id: String,
)

private fun CatalogSource.toResponse() =
    ExtensionSourceResponse(stored.id, stored.url, stored.name, stored.fetchedAt?.toString(), stored.error, entries.size, builtIn)

/** External add-on sources and their catalog – administrators only. */
internal fun Route.extensionCatalogRoutes(
    catalogs: ExtensionCatalogs,
    registry: ExtensionRegistry,
    auth: AuthService,
    addons: InstalledAddons?,
) {
    get("/api/v1/admin/extension-sources") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(catalogs.sources().map { it.toResponse() })
    }
    post("/api/v1/admin/extension-sources") {
        auth.requireAdmin(call) ?: return@post
        val body = call.receiveOrNull<ExtensionSourceRequest>() ?: return@post
        try {
            call.respond(HttpStatusCode.Created, catalogs.add(body.url).toResponse())
        } catch (e: InvalidExtensionException) {
            call.respondProblem(HttpStatusCode.UnprocessableEntity, "invalid-extension", e.message ?: e.reason, e.reason, e.params)
        }
    }
    delete("/api/v1/admin/extension-sources/{id}") {
        auth.requireAdmin(call) ?: return@delete
        val id = call.sourceId() ?: return@delete
        call.removeSource(catalogs, id)
    }
    post("/api/v1/admin/extension-sources/{id}/refresh") {
        auth.requireAdmin(call) ?: return@post
        val id = call.sourceId() ?: return@post
        catalogs.refresh(id)?.let { call.respond(it.toResponse()) } ?: call.sourceMissing()
    }
    catalogRoute(catalogs, registry, auth, addons)
    installRoutes(catalogs, registry, auth, addons)
}

/** Add-ons from all sources with information whether the same add-on is on the server. */
private fun Route.catalogRoute(
    catalogs: ExtensionCatalogs,
    registry: ExtensionRegistry,
    auth: AuthService,
    addons: InstalledAddons?,
) {
    get("/api/v1/admin/extension-catalog") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val installed = registry.list().associate { it.manifest.id to it.manifest.version }
        call.respond(
            catalogs.sources().flatMap { source ->
                source.entries.map { e ->
                    val offer = addons?.offer(e)
                    // The signed descriptor carries no changes – they come from the catalog entry.
                    val m = offer?.manifest?.let { it.copy(changelog = it.changelog.ifEmpty { e.manifest.changelog }) } ?: e.manifest
                    val external = registry.external(m.id)
                    val canUpdate = offer != null && external != null && addons.canUpdate(offer, external)
                    val blocked = external != null && newerVersion(m.version, external.manifest.version) && !canUpdate
                    val problem = installProblem(e.packageUrl, addons?.available() == true, offer != null, blocked)
                    CatalogExtensionResponse(
                        source.stored.id,
                        source.stored.name ?: source.stored.url,
                        m.id,
                        m.name,
                        m.version,
                        m.author,
                        m.homepage,
                        m.license,
                        m.icon,
                        m.description,
                        m.points.map { it.code },
                        m.libraryTypes.map { it.code },
                        m.changelog.map { ExtensionChangelogResponse(it.version, it.date, it.changes) },
                        installed[m.id],
                        problem == null && (m.id !in installed || canUpdate),
                        offer?.consent,
                        problem,
                        m.publicStreams,
                        extensionLogo(registry, m.id),
                        offer?.permissions().orEmpty(),
                    )
                }
            },
        )
    }
}

private fun Route.installRoutes(
    catalogs: ExtensionCatalogs,
    registry: ExtensionRegistry,
    auth: AuthService,
    addons: InstalledAddons?,
) {
    post("/api/v1/admin/extension-catalog/{source}/{id}/install") {
        auth.requireAdmin(call) ?: return@post
        val manager = addons
        if (manager == null) {
            call.addonRuntimeMissing()
            return@post
        }
        val id = call.parameters["id"]
        val source = call.parameters["source"]?.toLongOrNull()
        val entry =
            catalogs
                .sources()
                .firstOrNull { it.stored.id == source }
                ?.entries
                ?.firstOrNull { it.manifest.id == id }
        if (entry == null) {
            call.sourceMissing()
            return@post
        }
        val body = call.receiveOrNull<InstallAddonRequest>() ?: return@post
        try {
            val installed = withContext(Dispatchers.IO) { manager.install(entry, body.consent, registry) }
            call.respond(HttpStatusCode.Created, InstalledAddonResponse(installed))
        } catch (e: InvalidExtensionException) {
            call.respondProblem(HttpStatusCode.UnprocessableEntity, "invalid-extension", e.message ?: e.reason, e.reason)
        }
    }
    delete("/api/v1/admin/extensions/{id}") {
        auth.requireAdmin(call) ?: return@delete
        if (addons == null) {
            call.addonRuntimeMissing()
            return@delete
        }
        // ?data=delete deletes the add-on data too; without the parameter it stays for a later installation.
        val keepData = call.request.queryParameters["data"] != "delete"
        val removed = withContext(Dispatchers.IO) { addons.uninstall(call.parameters["id"].orEmpty(), registry, keepData) }
        if (removed) call.respond(HttpStatusCode.NoContent) else call.sourceMissing()
    }
}

private suspend fun ApplicationCall.addonRuntimeMissing() =
    respondProblem(
        HttpStatusCode.ServiceUnavailable,
        "invalid-extension",
        "The isolated add-on runner is not available",
        "addon-runtime",
    )

/** Removes a source; the built-in official catalog is refused with 409. */
private suspend fun ApplicationCall.removeSource(
    catalogs: ExtensionCatalogs,
    id: Long,
) {
    try {
        if (catalogs.remove(id)) respond(HttpStatusCode.NoContent) else sourceMissing()
    } catch (e: InvalidExtensionException) {
        respondProblem(HttpStatusCode.Conflict, "source-built-in", e.message ?: e.reason, e.reason, e.params)
    }
}

private suspend fun ApplicationCall.sourceId(): Long? = parameters["id"]?.toLongOrNull() ?: null.also { sourceMissing() }

private suspend fun ApplicationCall.sourceMissing() =
    respondProblem(HttpStatusCode.NotFound, "not-found", "The add-on source does not exist", "extension-source")

/** Why the catalog version cannot be installed; null = it can. */
private fun installProblem(
    packageUrl: String?,
    runtime: Boolean,
    signed: Boolean,
    settingsBlocked: Boolean,
): String? =
    when {
        packageUrl == null -> "catalog-no-package"
        !runtime -> "addon-runtime"
        !signed -> "addon-signature"
        settingsBlocked -> "addon-settings"
        else -> null
    }
