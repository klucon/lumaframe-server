/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AdminService
import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.auth.SetupService
import cz.klucon.lumaframe.server.domain.ServerInfo
import cz.klucon.lumaframe.server.extensions.ExtensionCatalogs
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.external.AddonUpdates
import cz.klucon.lumaframe.server.extensions.external.InstalledAddons
import cz.klucon.lumaframe.server.library.ScanService
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.routing

/**
 * Registers the server's public HTTP API.
 * [isHealthy] checks the dependencies (database); on failure `/health` returns status 503.
 */
fun Application.lumaframeApi(
    info: ServerInfo,
    isHealthy: () -> Boolean = { true },
    auth: AuthService? = null,
    context: RequestContext = RequestContext(emptyList()),
    setup: Pair<SetupService, SetupEnvironment>? = null,
    admin: Pair<AdminService, AdminContext>? = null,
    profiles: ProfileService? = null,
    scans: ScanService? = null,
    catalog: CatalogContext? = null,
    webResources: String? = null,
    extensions: ExtensionRegistry? = null,
    catalogs: ExtensionCatalogs? = null,
    addons: InstalledAddons? = null,
    /** Add-on updates from the catalog; null = no add-on runner. */
    addonUpdates: AddonUpdates? = null,
) {
    install(ContentNegotiation) { json() }
    install(PartialContent) // HTTP Range for direct play (seeking in the player)
    securityBaseline()
    routing {
        get("/health") {
            if (isHealthy()) {
                call.respondText("OK")
            } else {
                call.respondText("UNAVAILABLE", status = HttpStatusCode.ServiceUnavailable)
            }
        }
        get("/api/v1/system/info") { call.respond(SystemInfoResponse(info.name, info.version, info.serverId)) }
        openApiRoute()
        if (auth != null) {
            authRoutes(auth, context)
            devicePairingRoutes(
                auth,
                cz.klucon.lumaframe.server.auth
                    .DevicePairing(auth),
                context,
            )
        }
        if (auth != null && setup != null) setupRoutes(setup.first, auth, context, setup.second, scans)
        if (auth != null &&
            admin != null
        ) {
            adminSection(auth, admin, scans, catalog, ExtensionServices(extensions, catalogs, addons, addonUpdates))
        }
        if (auth != null && profiles != null) profileRoutes(profiles, auth, context, scans, extensions)
        if (auth != null && profiles != null && catalog != null) mediaSection(catalog, profiles, auth, extensions, RemoteHub())
        // The web interface (setup wizard, admin) from the JAR resources.
        if (webResources != null) webRoutes(webResources)
    }
}

/** Catalog, playback and video on demand for signed-in users. */
private fun Route.mediaSection(
    catalog: CatalogContext,
    profiles: ProfileService,
    auth: AuthService,
    extensions: ExtensionRegistry?,
    remote: RemoteHub,
    together: TogetherHub = TogetherHub(),
) {
    catalogRoutes(catalog, profiles, auth)
    catalog.notifications?.let { notificationRoutes(it, profiles, auth) }
    catalog.requests?.let { mediaRequestRoutes(it, catalog.notifications, auth) }
    vaultRoutes(profiles, auth)
    extensions?.let { vodRoutes(it, catalog, profiles, auth) }
    playbackRoutes(catalog, profiles, auth)
    hlsRoutes(catalog, profiles, auth)
    offlineRoutes(catalog, profiles, auth)
    remoteRoutes(remote, catalog, profiles, auth)
    togetherRoutes(together, catalog, profiles, auth)
    catalog.random?.let { trailerRoutes(it, catalog, profiles, auth) }
    statsRoutes(catalog.watchStats, catalog, profiles, auth)
    todayRoutes(catalog, profiles, auth)
    virtualChannelRoutes(catalog, profiles, auth)
    catalog.streamlet?.let { streamletRoutes(catalog, profiles, auth, it) }
}

/** Add-ons for the admin: registry, catalog sources, isolated add-ons and their updates. */
private data class ExtensionServices(
    val registry: ExtensionRegistry?,
    val catalogs: ExtensionCatalogs?,
    val addons: InstalledAddons?,
    val updates: AddonUpdates?,
)

/** Add-ons in the admin: built-in and isolated add-ons, catalog sources and updates. */
private fun Route.extensionSection(
    auth: AuthService,
    extensions: ExtensionServices,
) {
    extensions.registry?.let { registry ->
        extensionRoutes(registry, auth, extensions.catalogs)
        extensions.catalogs?.let { extensionCatalogRoutes(it, registry, auth, extensions.addons) }
    }
    extensions.updates?.let { addonUpdateRoutes(it, auth) }
}

/** Server administration: users, libraries, scans, own account and add-ons. */
private fun Route.adminSection(
    auth: AuthService,
    admin: Pair<AdminService, AdminContext>,
    scans: ScanService?,
    catalog: CatalogContext?,
    extensions: ExtensionServices,
) {
    adminRoutes(admin.first, auth, admin.second, scans)
    if (scans != null) scanRoutes(scans, auth, catalog?.health)
    catalog?.live?.let { recordingAdminRoutes(it, admin.first, auth, scans) }
    meRoutes(admin.first, auth)
    extensionSection(auth, extensions)
    catalog?.mediaManager?.let { mediaManagerRoutes(it, catalog.identification, auth) }
    catalog?.subtitles?.let { subtitleRoutes(it, auth) }
    catalog?.downloads?.let { addonItemRoutes(it, auth) }
    catalog?.overrides?.let { metadataEditRoutes(catalog, it, auth) }
    catalog?.libraryCheck?.let { checkRoutes(it, auth) }
    catalog?.mediaWriter?.let { w -> catalog.writePlans?.let { writeRoutes(w, it, scans, auth) } }
    catalog?.renamer?.let { r -> catalog.renamePlans?.let { renameRoutes(r, it, scans, auth) } }
    catalog?.renamer?.let { r ->
        catalog.renamePlans?.let { proposalRoutes(ProposalContext(r, it, catalog.writeProposals, catalog.libraryCheck), scans, auth) }
    }
}

/** The API contract (OpenAPI 3.1) – the single source of truth for clients. */
private fun Route.openApiRoute() {
    get("/api/v1/openapi.yaml") {
        val spec =
            Application::class.java.classLoader
                .getResource(OPENAPI_RESOURCE)
                ?.readText()
        if (spec == null) {
            call.respondText("", status = HttpStatusCode.NotFound)
        } else {
            call.respondText(spec, ContentType("application", "yaml"))
        }
    }
}

/** Location of the OpenAPI specification in the server-api module resources. */
const val OPENAPI_RESOURCE = "openapi/lumaframe-api.yaml"

private const val IMMUTABLE = "public, max-age=31536000, immutable"

/**
 * The web interface from the JAR resources. Cache: always revalidate index.html (otherwise the browser keeps the old version
 * even after F5); files in /assets/ have a content hash in their name, never change and may be cached forever.
 */
private fun Route.webRoutes(webResources: String) {
    staticResources("/", webResources) {
        modify { url, call ->
            val immutable = "/assets/" in url.path
            call.response.header(HttpHeaders.CacheControl, if (immutable) IMMUTABLE else "no-cache")
        }
    }
}

/**
 * Security headers for all responses and an unexpected exception as a `Problem` (RFC 9457) instead of a bare 500.
 * Ktor exceptions (bad request, not found, size) have their own status codes – they pass unchanged.
 */
private fun Application.securityBaseline() {
    val log = org.slf4j.LoggerFactory.getLogger("cz.klucon.lumaframe.server.api.Api")
    intercept(io.ktor.server.application.ApplicationCallPipeline.Plugins) {
        context.response.headers.append("X-Content-Type-Options", "nosniff", safeOnly = false)
        context.response.headers.append("X-Frame-Options", "SAMEORIGIN", safeOnly = false)
        val e = runCatching { proceed() }.exceptionOrNull() ?: return@intercept
        val passThrough = e is kotlinx.coroutines.CancellationException || e is Error || e.javaClass.name.startsWith("io.ktor.")
        if (passThrough || context.response.isCommitted) throw e
        log.error(
            "Unexpected error {} {}",
            context.request.local.method.value,
            context.request.local.uri
                .substringBefore('?'),
            e,
        )
        context.respondProblem(HttpStatusCode.InternalServerError, "internal-error", "Unexpected server error")
    }
}
