/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.extensions.BuiltinLogos
import cz.klucon.lumaframe.server.extensions.ChangelogEntry
import cz.klucon.lumaframe.server.extensions.ExtensionCatalogs
import cz.klucon.lumaframe.server.extensions.ExtensionChange
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.ExtensionView
import cz.klucon.lumaframe.server.extensions.InvalidExtensionException
import cz.klucon.lumaframe.server.extensions.ServerOptions
import cz.klucon.lumaframe.server.extensions.SettingSpec
import cz.klucon.lumaframe.server.extensions.SettingsPage
import cz.klucon.lumaframe.server.storage.ExtensionEvent
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable

@Serializable
data class ExtensionSettingResponse(
    val key: String,
    /** text | secret | boolean | number | choice */
    val type: String,
    val required: Boolean,
    val default: String?,
    val choices: List<String>,
    /** connection | features | rules | general */
    val section: String,
    /** Label and help in languages (cs, en). */
    val label: Map<String, String>,
    val help: Map<String, String>,
    val options: List<ExtensionOptionResponse>,
    /** The add-on page; null = by `section`. */
    val page: String? = null,
)

/** A settings page defined by the add-on. */
@Serializable
data class ExtensionPageResponse(
    val id: String,
    val label: Map<String, String>,
    val icon: String,
    val help: Map<String, String>,
    /** Server blocks on the page: vod-categories | live-categories | live-stream | libraries */
    val widgets: List<String>,
)

/** Items of a download add-on: the list description and the settings of each item. */
@Serializable
data class ExtensionItemsResponse(
    val label: Map<String, String>,
    /** The key of the setting that is the item name. */
    val titleKey: String,
    /** The key of the setting with the check interval in hours; null = once a day. */
    val intervalKey: String?,
    val settings: List<ExtensionSettingResponse>,
    /** Setting groups in the item form (settings by `page`). */
    val groups: List<ExtensionPageResponse>,
)

/** Server options for the add-on; null = default. */
@Serializable
data class ExtensionServerOptionsRequest(
    val options: Map<String, String?>,
)

@Serializable
data class ExtensionOptionResponse(
    val value: String,
    val label: Map<String, String>,
    val help: Map<String, String>,
)

@Serializable
data class ExtensionEventResponse(
    val at: String,
    /** info | error */
    val level: String,
    /** The English text; clients with a template for [code] show it in the user's language instead. */
    val message: String,
    val code: String?,
    val params: Map<String, String>,
)

@Serializable
data class ExtensionChangelogResponse(
    val version: String,
    val date: String,
    /** Changes by language (cs, en). */
    val changes: Map<String, List<String>>,
)

@Serializable
data class ExtensionStatsResponse(
    /** Images filled in. */
    val imagesFound: Int,
    /** Items the add-on has no image for. */
    val imagesMissing: Int,
    val lastLookup: String?,
)

/** An add-on in the admin: manifest and state; secrets only as a list of the keys that are set. */
@Serializable
data class ExtensionResponse(
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val homepage: String?,
    /** Description by language (cs, en). */
    val description: Map<String, String>,
    /** metadata | images | subtitles | notifications */
    val points: List<String>,
    /** Library types; empty = all. */
    val libraryTypes: List<String>,
    val settings: List<ExtensionSettingResponse>,
    val enabled: Boolean,
    val position: Int,
    val values: Map<String, String>,
    val secretsSet: List<String>,
    /** null = all suitable libraries. */
    val libraryIds: List<Long>?,
    val lastError: ExtensionEventResponse?,
    val license: String,
    val icon: String,
    /** Newest first. */
    val changelog: List<ExtensionChangelogResponse>,
    val stats: ExtensionStatsResponse?,
    /** Permission: live TV streams from any public address. */
    val publicStreams: Boolean = false,
    /** The provider logo from the add-on package; null = the add-on provides no logo. */
    val logo: String? = null,
    /** An enrichment add-on: IDs of the base add-ons whose data it extends. */
    val extends: List<String> = emptyList(),
    /** Settings pages in menu order; empty = the admin derives them. */
    val pages: List<ExtensionPageResponse> = emptyList(),
    /** Errors in the last 24 hours. */
    val recentErrors: Int = 0,
    /** Items of a download add-on; null = the add-on has no items. */
    val items: ExtensionItemsResponse? = null,
    /** Catalog add-on permissions on top of domains, for example `folders`; built-in add-ons have none. */
    val permissions: List<String> = emptyList(),
)

/** An add-on change; an omitted field = unchanged, `settings` with a null value deletes the setting. */
@Serializable
data class ExtensionUpdateRequest(
    val enabled: Boolean? = null,
    val position: Int? = null,
    val settings: Map<String, String?>? = null,
    val libraryIds: List<Long>? = null,
    val allLibraries: Boolean? = null,
)

@Serializable
data class ExtensionTestResponse(
    val ok: Boolean,
    val message: String?,
)

private fun ExtensionEvent.toResponse() =
    ExtensionEventResponse(
        at.toString(),
        level,
        withoutAddresses(text.message),
        text.code,
        text.params.mapValues {
            withoutAddresses(it.value)
        },
    )

private val URL_IN_TEXT = Regex("""\b[a-zA-Z][a-zA-Z0-9+.-]*://\S+""")
private val HOST_IN_TEXT = Regex("""\b(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\.)+[a-zA-Z]{2,}(?::\d{1,5})?\b""")
private val IP_IN_TEXT = Regex("""\b\d{1,3}(?:\.\d{1,3}){3}(?::\d{1,5})?\b""")

/** Log messages without the addresses the add-on communicates with (addresses are not shown in the admin). */
internal fun withoutAddresses(message: String): String =
    listOf(URL_IN_TEXT, IP_IN_TEXT, HOST_IN_TEXT).fold(message) { text, pattern -> pattern.replace(text, "…") }

/** The add-on logo address; the version in the address refreshes the browser cache after an add-on update. */
internal fun extensionLogo(
    registry: ExtensionRegistry,
    id: String,
): String? {
    val external = registry.external(id)
    return when {
        external?.logo != null -> "/api/v1/extensions/$id/logo?v=" + external.manifest.version
        external == null && BuiltinLogos.png(id) != null -> "/api/v1/extensions/$id/logo?v=" + registry.get(id)?.manifest?.version
        else -> null
    }
}

private fun ExtensionView.toResponse(
    logo: String? = null,
    catalogChangelog: List<ChangelogEntry> = emptyList(),
    permissions: List<String> = emptyList(),
) = ExtensionResponse(
    manifest.id,
    manifest.name,
    manifest.version,
    manifest.author,
    manifest.homepage,
    manifest.description,
    manifest.points.map { it.code },
    manifest.libraryTypes.map { it.code },
    manifest.settings.map { it.toResponse() },
    enabled,
    position,
    settings,
    secretsSet.sorted(),
    libraryIds,
    lastError?.toResponse(),
    manifest.license,
    manifest.icon,
    manifest.changelog.ifEmpty { catalogChangelog }.map { ExtensionChangelogResponse(it.version, it.date, it.changes) },
    images?.let { ExtensionStatsResponse(it.found, it.missing, it.lastLookup?.toString()) },
    manifest.publicStreams,
    logo,
    manifest.extends,
    manifest.pages.map { it.toResponse() },
    recentErrors,
    manifest.items?.let { i ->
        ExtensionItemsResponse(i.label, i.titleKey, i.intervalKey, i.settings.map { it.toResponse() }, i.groups.map { it.toResponse() })
    },
    permissions,
)

private fun SettingSpec.toResponse() =
    ExtensionSettingResponse(
        key,
        type.code,
        required,
        default,
        choices,
        section.code,
        label,
        help,
        options.map { ExtensionOptionResponse(it.value, it.label, it.help) },
        page,
    )

private fun SettingsPage.toResponse() = ExtensionPageResponse(id, label, icon, help, widgets)

/** Add-on management – administrators only. */
internal fun Route.extensionRoutes(
    registry: ExtensionRegistry,
    auth: AuthService,
    catalogs: ExtensionCatalogs? = null,
) {
    get("/api/v1/admin/extensions") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(
            registry.list().map {
                it.toResponse(
                    extensionLogo(registry, it.manifest.id),
                    catalogs.changelog(it),
                    registry.external(it.manifest.id)?.permissions.orEmpty(),
                )
            },
        )
    }
    get("/api/v1/admin/extensions/{id}/events") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val id = call.extensionId(registry) ?: return@get
        val limit =
            call.request.queryParameters["limit"]
                ?.toIntOrNull()
                ?.coerceIn(1, MAX_EVENTS) ?: MAX_EVENTS
        call.respond(registry.events(id, limit).map { it.toResponse() })
    }
    delete("/api/v1/admin/extensions/{id}/events") {
        auth.requireAdmin(call) ?: return@delete
        val id = call.extensionId(registry) ?: return@delete
        registry.clearEvents(id)
        call.respond(HttpStatusCode.NoContent)
    }
    patch("/api/v1/admin/extensions/{id}") {
        auth.requireAdmin(call) ?: return@patch
        val id = call.extensionId(registry) ?: return@patch
        val body = call.receiveOrNull<ExtensionUpdateRequest>() ?: return@patch
        val change = ExtensionChange(body.enabled, body.position, body.settings, body.libraryIds, body.allLibraries)
        try {
            val view = registry.update(id, change)!!
            call.respond(
                view.toResponse(extensionLogo(registry, id), catalogs.changelog(view), registry.external(id)?.permissions.orEmpty()),
            )
        } catch (e: InvalidExtensionException) {
            call.respondProblem(HttpStatusCode.UnprocessableEntity, "invalid-extension", e.message ?: e.reason, e.reason, e.params)
        }
    }
    extensionServerOptions(registry, auth, catalogs)
    post("/api/v1/admin/extensions/{id}/test") {
        auth.requireAdmin(call) ?: return@post
        val id = call.extensionId(registry) ?: return@post
        val problem = registry.test(id)
        call.respond(ExtensionTestResponse(problem == null, problem?.let(::withoutAddresses)))
    }
}

/** Server options for the add-on: automatic update, live TV quality and connections. */
private fun Route.extensionServerOptions(
    registry: ExtensionRegistry,
    auth: AuthService,
    catalogs: ExtensionCatalogs?,
) {
    put("/api/v1/admin/extensions/{id}/server-options") {
        auth.requireAdmin(call) ?: return@put
        val id = call.extensionId(registry) ?: return@put
        val body = call.receiveOrNull<ExtensionServerOptionsRequest>() ?: return@put
        if (body.options.isEmpty() || !body.options.all { (key, value) -> ServerOptions.valid(key, value) }) {
            return@put call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Invalid server option")
        }
        val view = registry.setServerOptions(id, body.options)!!
        call.respond(view.toResponse(extensionLogo(registry, id), catalogs.changelog(view), registry.external(id)?.permissions.orEmpty()))
    }
}

/**
 * The changelog of an isolated add-on from the catalog: the signed descriptor does not carry it, the catalog does (an entry
 * with the same version, or a newer one – then only changes up to the installed version).
 */
private fun ExtensionCatalogs?.changelog(view: ExtensionView): List<ChangelogEntry> {
    if (this == null || view.manifest.changelog.isNotEmpty()) return emptyList()
    val entries =
        runCatching { sources() }
            .getOrDefault(emptyList())
            .flatMap { it.entries }
            .filter { it.manifest.id == view.manifest.id }
            .flatMap { it.manifest.changelog }
            .distinctBy { it.version }
    val installed = entries.indexOfFirst { it.version == view.manifest.version }
    return if (installed < 0) emptyList() else entries.drop(installed)
}

private suspend fun ApplicationCall.extensionId(registry: ExtensionRegistry): String? {
    val id = parameters["id"]?.takeIf { registry.get(it) != null }
    if (id == null) respondProblem(HttpStatusCode.NotFound, "not-found", "The add-on does not exist", "extension")
    return id
}

private const val MAX_EVENTS = 200
