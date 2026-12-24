/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.external.AddonProviderFailure
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A platform title with the add-on it comes from (the provider's badge and logo). */
@Serializable
data class VodMixedResponse(
    val title: JsonObject,
    /** The same title from other platforms. */
    val others: List<JsonObject>,
)

@Serializable
data class VodBrowseResponse(
    val items: List<VodMixedResponse>,
    /** Some platform did not respond – the catalog is incomplete. */
    val partial: Boolean,
    /** Some platform offers no catalog (search only). */
    val unsupported: Boolean,
)

/** One result title: library titles (`local`, the first = the main one) and platform sources (`sources`). */
@Serializable
data class VodTitleGroupResponse(
    /** movie | series | episode | video … (for platforms `show` = `series`). */
    val kind: String,
    val local: List<ItemSummaryResponse>,
    val sources: List<JsonObject>,
)

@Serializable
data class VodSearchResponse(
    val items: List<ItemSummaryResponse>,
    val people: List<PersonHitResponse>,
    /** Library and platform titles merged per title, in order: the library, then the platforms. */
    val titles: List<VodTitleGroupResponse>,
    val partial: Boolean,
)

private const val MIN_QUERY = 2
private const val MAX_QUERY = 120
private const val LOCAL_RESULTS = 60
private const val RETRY_MILLIS = 600L

/** Errors where a retry does not help (otherwise one retry – the provider occasionally fails once). */
private val FINAL_FAILURES = setOf("catalog-unsupported", "provider-auth", "provider-account")

/**
 * Video on demand for all clients: the shuffled platform catalog and search in the library and on platforms
 * with merging of the same titles. The logic used to be only in the web (`vod.js`).
 */
internal fun Route.vodRoutes(
    registry: ExtensionRegistry,
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/vod/browse") {
        val session = auth.sessionOf(call) ?: return@get call.unauthorized()
        call.response.header(HttpHeaders.CacheControl, "no-store")
        if (!profiles.canAccessVod(session)) {
            return@get call.respond(VodBrowseResponse(emptyList(), partial = false, unsupported = false))
        }
        val provider = call.request.queryParameters["provider"]?.takeIf { it.isNotBlank() }
        val addons = withContext(Dispatchers.IO) { vodAddons(registry) }.filter { provider == null || it.id == provider }
        val results = fanOut(registry, addons) { addon -> invokeVod(registry, addon.id, "browse", JsonObject(emptyMap())) }
        val lists = results.map { it.titles }
        val mixed = mixVod(lists) { it.first }
        call.respond(
            VodBrowseResponse(
                mixed.map { m -> VodMixedResponse(m.title.second, m.others.map { it.second }) },
                partial = results.any { it.failure != null && it.failure != "catalog-unsupported" },
                unsupported = results.any { it.failure == "catalog-unsupported" },
            ),
        )
    }
    get("/api/v1/vod/search") {
        val session = auth.sessionOf(call) ?: return@get call.unauthorized()
        val q =
            call.request.queryParameters["q"]
                ?.trim()
                .orEmpty()
                .take(MAX_QUERY)
        if (q.length < MIN_QUERY) {
            return@get call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Enter at least 2 characters", "search-too-short")
        }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
        val local =
            withContext(Dispatchers.IO) {
                catalog.search?.takeIf { visible.isNotEmpty() }?.search(visible, q, LOCAL_RESULTS)
            }
        val items = local?.items.orEmpty().map { it.toResponse() }
        // Only one platform: the client asks platforms separately and shows results as they come (fast ones do not wait for slow ones).
        val provider = call.request.queryParameters["provider"]?.takeIf { it.isNotBlank() }
        val addons =
            if (profiles.canAccessVod(session)) {
                withContext(Dispatchers.IO) { vodAddons(registry) }.filter { provider == null || it.id == provider }
            } else {
                emptyList()
            }
        val results = providerSearch(registry, addons, q)
        val found = results.flatMap { it.titles }.filter { relevantVod(it.first, q) }
        val titles = combined(registry, items, found)
        call.respond(VodSearchResponse(items, local?.people.orEmpty().map(::personHit), titles, results.any { it.failure != null }))
    }
    vodSources(registry, catalog, profiles, auth)
}

/** Platform sources for a library title (movie or series detail: "Also on …"). */
private fun Route.vodSources(
    registry: ExtensionRegistry,
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/vod/sources") {
        val session = auth.sessionOf(call) ?: return@get call.unauthorized()
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val visible = profiles.visibleLibraries(session).map { it.id }.toSet()
        val item =
            call.request.queryParameters["item"]
                ?.toLongOrNull()
                ?.let { id -> withContext(Dispatchers.IO) { catalog.queries.detail(id) } }
                ?.summary
                ?.takeIf { it.libraryId in visible }
                ?.toResponse()
                ?: return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The item does not exist", "item")
        val title = item.title.trim().take(MAX_QUERY)
        if (item.kind !in setOf("movie", "series") || title.length < MIN_QUERY || !profiles.canAccessVod(session)) {
            return@get call.respond(emptyList<JsonObject>())
        }
        val addons = withContext(Dispatchers.IO) { vodAddons(registry) }
        val found = providerSearch(registry, addons, title).flatMap { it.titles }
        call.respond(combined(registry, listOf(item), found).first().sources)
    }
}

/** Search on all platforms concurrently. */
private suspend fun providerSearch(
    registry: ExtensionRegistry,
    addons: List<ExternalVideoResponse>,
    q: String,
) = fanOut(registry, addons) { addon -> invokeVod(registry, addon.id, "search", JsonObject(mapOf("query" to JsonPrimitive(q)))) }

/** Library titles and found platform sources merged per title (a year missing at a source is filled in by the detail). */
private suspend fun combined(
    registry: ExtensionRegistry,
    items: List<ItemSummaryResponse>,
    found: List<Pair<VodEntry, JsonObject>>,
): List<VodTitleGroupResponse> {
    val localEntries = items.map { VodEntry.of(it) }
    val sources = enrich(registry, localEntries, found)
    val byKey = sources.associateBy { it.first.key }
    val itemsByKey = items.associateBy { "local:${it.id}" }
    return combineVod(localEntries, sources.map { it.first }).map { group ->
        val first = group.local.firstOrNull() ?: group.sources.first()
        VodTitleGroupResponse(
            first.kind,
            group.local.mapNotNull { itemsByKey[it.key] },
            group.sources.mapNotNull { byKey[it.key]?.second },
        )
    }
}

/** The result of one platform: titles (with the add-on) or an error code. */
private class ProviderResult(
    val titles: List<Pair<VodEntry, JsonObject>>,
    val failure: String?,
)

/** All platforms concurrently; an error of one does not stop the others. One retry on an outage. */
private suspend fun fanOut(
    registry: ExtensionRegistry,
    addons: List<ExternalVideoResponse>,
    call: (ExternalVideoResponse) -> JsonElement?,
): List<ProviderResult> =
    coroutineScope {
        addons
            .map { addon ->
                async(Dispatchers.IO) {
                    val attempt = { runCatching { call(addon) } }
                    val first = attempt()
                    val code = (first.exceptionOrNull() as? AddonProviderFailure)?.code
                    val outcome =
                        if (first.isFailure && code !in FINAL_FAILURES) {
                            delay(RETRY_MILLIS)
                            attempt()
                        } else {
                            first
                        }
                    outcome.fold(
                        onSuccess = { value -> ProviderResult(withAddon(registry, addon, value), null) },
                        onFailure = { ProviderResult(emptyList(), (it as? AddonProviderFailure)?.code ?: "addon-transport") },
                    )
                }
            }.awaitAll()
    }

private fun domains(
    registry: ExtensionRegistry,
    id: String,
) = registry
    .external(id)
    ?.manifest
    ?.domains
    .orEmpty()

private fun withAddon(
    registry: ExtensionRegistry,
    addon: ExternalVideoResponse,
    value: JsonElement?,
): List<Pair<VodEntry, JsonObject>> =
    sanitizeVodTitles(value as? JsonArray, domains(registry, addon.id))
        .orEmpty()
        .filterIsInstance<JsonObject>()
        .map { title ->
            val marked = JsonObject(VOD_POSTERS.fill(registry, title) + ("addon" to addonJson(addon)))
            VodEntry.of(addon.id, title) to marked
        }

private fun addonJson(addon: ExternalVideoResponse) =
    JsonObject(
        buildMap {
            put("id", JsonPrimitive(addon.id))
            put("name", JsonPrimitive(addon.name))
            put("icon", JsonPrimitive(addon.icon))
            addon.logo?.let { put("logo", JsonPrimitive(it)) }
        },
    )

/** Sources without a year that could join a library title get the year from the detail (at most 6 concurrently). */
private suspend fun enrich(
    registry: ExtensionRegistry,
    local: List<VodEntry>,
    found: List<Pair<VodEntry, JsonObject>>,
): List<Pair<VodEntry, JsonObject>> {
    val wanted = vodNeedingDetail(local, found.map { it.first }).map { it.key }.toSet()
    if (wanted.isEmpty()) return found
    val replaced =
        coroutineScope {
            found
                .filter { it.first.key in wanted }
                .map { (entry, title) ->
                    async(Dispatchers.IO) {
                        val addon = title["addon"] as JsonObject
                        val request =
                            JsonObject(
                                listOfNotNull(
                                    "id" to JsonPrimitive(title.vodText("id")),
                                    title.vodText("providerId")?.let { "providerId" to JsonPrimitive(it) },
                                ).toMap(),
                            )
                        val id = addon.vodText("id").orEmpty()
                        runCatching { registry.invokeExternal(id, "detail", request) as? JsonObject }
                            .getOrNull()
                            ?.let { sanitizeVodTitle(it, domains(registry, id)) }
                            ?.let { detail ->
                                val merged = JsonObject(title + detail + ("addon" to addon))
                                entry.key to (VodEntry.of(entry.addon.orEmpty(), merged) to merged)
                            }
                    }
                }.awaitAll()
                .filterNotNull()
                .toMap()
        }
    return found.map { replaced[it.first.key] ?: it }
}
