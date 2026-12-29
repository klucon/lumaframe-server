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
import cz.klucon.lumaframe.server.library.ImageService
import cz.klucon.lumaframe.server.library.LibraryScanner
import cz.klucon.lumaframe.server.library.ScanService
import cz.klucon.lumaframe.server.library.renamer.MediaRenamer
import cz.klucon.lumaframe.server.platform.FolderBrowser
import cz.klucon.lumaframe.server.playback.OfflineManager
import cz.klucon.lumaframe.server.playback.TranscodeManager
import cz.klucon.lumaframe.server.storage.AccountStore
import cz.klucon.lumaframe.server.storage.BackupSettings
import cz.klucon.lumaframe.server.storage.BookQueries
import cz.klucon.lumaframe.server.storage.CatalogQueries
import cz.klucon.lumaframe.server.storage.CatalogStore
import cz.klucon.lumaframe.server.storage.DeviceStore
import cz.klucon.lumaframe.server.storage.DisplayBoardStore
import cz.klucon.lumaframe.server.storage.FavoriteStore
import cz.klucon.lumaframe.server.storage.HealthQueries
import cz.klucon.lumaframe.server.storage.JobQueue
import cz.klucon.lumaframe.server.storage.LibraryExportQueries
import cz.klucon.lumaframe.server.storage.MediaManagerQueries
import cz.klucon.lumaframe.server.storage.MediaRequestStore
import cz.klucon.lumaframe.server.storage.MetadataHistoryStore
import cz.klucon.lumaframe.server.storage.NotificationStore
import cz.klucon.lumaframe.server.storage.OverrideStore
import cz.klucon.lumaframe.server.storage.PersonStore
import cz.klucon.lumaframe.server.storage.PhoneBackupStore
import cz.klucon.lumaframe.server.storage.PlaylistStore
import cz.klucon.lumaframe.server.storage.ProfileStore
import cz.klucon.lumaframe.server.storage.QueueQueries
import cz.klucon.lumaframe.server.storage.RandomQueries
import cz.klucon.lumaframe.server.storage.RenamePlanStore
import cz.klucon.lumaframe.server.storage.ScanStore
import cz.klucon.lumaframe.server.storage.SceneBookmarkStore
import cz.klucon.lumaframe.server.storage.ServerBackups
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.SmartCollectionStore
import cz.klucon.lumaframe.server.storage.TodayQueries
import cz.klucon.lumaframe.server.storage.UserAdminStore
import cz.klucon.lumaframe.server.storage.UserDataStore
import cz.klucon.lumaframe.server.storage.VirtualChannelStore
import cz.klucon.lumaframe.server.storage.WritePlanStore
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.plugin
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.testing.testApplication
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.serializer
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Path
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Contract test: the OpenAPI specification and the server must not diverge.
 * - every server route is in the specification and vice versa (method + path);
 * - every serialized DTO in the API package has a schema with the same fields, requiredness and nullability, and vice versa.
 * No database is used – the services are only assembled, the routes are not called.
 */
class ApiContractTest {
    private val spec: Map<String, Any?> =
        Yaml().load(javaClass.classLoader.getResourceAsStream(OPENAPI_RESOURCE) ?: error("Missing $OPENAPI_RESOURCE"))

    @Suppress("UNCHECKED_CAST")
    private fun map(value: Any?): Map<String, Any?> = value as Map<String, Any?>

    private val methods = setOf("get", "post", "put", "patch", "delete")

    private fun specRoutes(): Set<String> =
        map(spec["paths"])
            .flatMap { (path, ops) -> map(ops).keys.filter { it in methods }.map { "${it.uppercase()} $path" } }
            .toSet()

    private fun serverRoutes(): Set<String> {
        val ds =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DataSource::class.java)) { _, _, _ ->
                error("The contract test does not use the database")
            } as DataSource
        val accounts = AccountStore(ds)
        val auth = AuthService(accounts)
        val setupStore = SetupStore(ds)
        val setup = SetupService(setupStore, auth)
        val admin = AdminService(UserAdminStore(ds), setupStore, auth)
        val profiles = ProfileService(ProfileStore(ds), setupStore, auth)
        val catalog = CatalogStore(ds)
        val scanStore = ScanStore(ds)
        val scans = ScanService(catalog, scanStore, JobQueue(ds), LibraryScanner(catalog, scanStore, setupStore))
        val env = SetupEnvironment(8095, "0.0.0.0", null, FolderBrowser(emptyList()) { "" })
        val routes = mutableSetOf<String>()
        testApplication {
            application {
                lumaframeApi(
                    ServerInfo("Test", "0", "id"),
                    auth = auth,
                    setup = setup to env,
                    admin =
                        admin to
                            AdminContext(
                                ServerInfo("Test", "0", "id"),
                                env,
                                emptyList(),
                                tasks = tasks(ds),
                                webhooks = webhooks(ds),
                                devices =
                                    DeviceStore(ds),
                                backup = backup(setupStore),
                            ) { true },
                    profiles = profiles,
                    scans = scans,
                    extensions = extensions(ds),
                    catalogs =
                        cz.klucon.lumaframe.server.extensions.ExtensionCatalogs(
                            cz.klucon.lumaframe.server.storage
                                .ExtensionSourceStore(ds),
                            "test",
                        ),
                    catalog = catalogContext(ds),
                    addonUpdates = addonUpdates(ds, setupStore),
                )
                routes += plugin(RoutingRoot).getAllRoutes().mapNotNull(::describe)
            }
            startApplication()
        }
        return routes
    }

    private fun addonUpdates(
        ds: DataSource,
        settings: cz.klucon.lumaframe.server.storage.SetupStore,
    ): cz.klucon.lumaframe.server.extensions.external.AddonUpdates {
        val dir = kotlin.io.path.createTempDirectory("lumaframe-contract-addons")
        return cz.klucon.lumaframe.server.extensions.external.AddonUpdates(
            cz.klucon.lumaframe.server.extensions.ExtensionCatalogs(
                cz.klucon.lumaframe.server.storage
                    .ExtensionSourceStore(ds),
                "test",
            ),
            extensions(ds),
            cz.klucon.lumaframe.server.extensions.external.InstalledAddons(
                dir,
                dir.resolve("keys"),
                cz.klucon.lumaframe.server.extensions.external
                    .AddonRuntime(dir.resolve("runtime.sock")),
            ),
            settings,
        )
    }

    private fun tasks(ds: DataSource) =
        cz.klucon.lumaframe.server.storage.TaskScheduler(
            cz.klucon.lumaframe.server.storage
                .TaskStore(ds),
            maintenance =
                cz.klucon.lumaframe.server.storage.MaintenanceSettings(
                    cz.klucon.lumaframe.server.storage
                        .SetupStore(ds),
                ),
        )

    private fun webhooks(ds: DataSource): WebhookService {
        val store =
            cz.klucon.lumaframe.server.storage
                .WebhookStore(ds)
        return WebhookService(
            store,
            cz.klucon.lumaframe.server.storage
                .WebhookFeedQueries(ds),
            WebhookDispatcher(store),
        )
    }

    private fun backup(setupStore: SetupStore) =
        BackupContext(
            ServerBackups(kotlin.io.path.createTempDirectory("lumaframe-config"), "test"),
            BackupSettings(setupStore),
            { error("no database") },
            { error("no database") },
        )

    private fun catalogContext(ds: DataSource) =
        CatalogContext(
            CatalogQueries(ds),
            ImageService(
                java.nio.file.Path
                    .of("/nonexistent"),
            ),
            health =
                HealthQueries(ds),
            userData =
                UserDataStore(ds),
            people = PersonStore(ds),
            random = RandomQueries(ds),
            today = TodayQueries(ds),
            virtualChannels = VirtualChannelStore(ds),
            requests =
                MediaRequestStore(ds),
            queue = QueueQueries(ds),
            books = BookQueries(ds),
            favorites = FavoriteStore(ds),
            bookmarks = SceneBookmarkStore(ds),
            phoneBackup = PhoneBackupStore(ds),
            notifications = NotificationStore(ds),
            playlists = PlaylistStore(ds),
            collections =
                SmartCollectionStore(ds),
            live = LiveTvContext.create(extensions(ds), ds, "ffmpeg", kotlin.io.path.createTempDirectory("lumaframe-live")),
            mediaManager = MediaManagerQueries(ds),
            identification = identification(ds),
            subtitles = subtitles(ds),
            downloads = downloads(ds),
            overrides = OverrideStore(ds),
            metadataHistory =
                MetadataHistoryStore(ds),
            libraryExport =
                LibraryExportQueries(ds),
            devices =
                DeviceStore(ds),
            displayBoards =
                DisplayBoardStore(ds),
            mediaWriter =
                cz.klucon.lumaframe.server.library.writer.MediaWriter(
                    CatalogQueries(ds),
                    WritePlanStore(ds),
                    kotlin.io.path.createTempDirectory("lumaframe-backup"),
                ),
            writePlans = WritePlanStore(ds),
            renamer = MediaRenamer(RenamePlanStore(ds)),
            renamePlans = RenamePlanStore(ds),
            libraryCheck = libraryCheck(ds),
            streamlet =
                StreamletContext(
                    cz.klucon.lumaframe.server.platform.MediaSigner
                        .openOrCreate(kotlin.io.path.createTempDirectory("lumaframe-sign")),
                    null,
                    cz.klucon.lumaframe.server.storage
                        .StreamletQueries(ds),
                ),
            transcodes = TranscodeManager(null, Path.of("/nonexistent")),
            offline = OfflineManager(null, Path.of("/nonexistent")),
        )

    private fun libraryCheck(ds: DataSource) =
        cz.klucon.lumaframe.server.extensions.LibraryCheck(
            extensions(ds),
            cz.klucon.lumaframe.server.storage
                .CheckQueries(ds),
            HealthQueries(ds),
            cz.klucon.lumaframe.server.storage
                .IgnoreStore(ds),
            { emptyList() },
        )

    private fun downloads(ds: DataSource) =
        cz.klucon.lumaframe.server.extensions.downloads.DownloadItems(
            extensions(ds),
            cz.klucon.lumaframe.server.storage
                .AddonItemStore(ds),
            { emptyList() },
        )

    private fun subtitles(ds: DataSource) =
        cz.klucon.lumaframe.server.extensions.subtitles
            .SubtitleService(
                extensions(ds),
                cz.klucon.lumaframe.server.storage
                    .SubtitleStore(ds),
                { emptyList() },
            )

    private fun identification(ds: DataSource): cz.klucon.lumaframe.server.extensions.Identification {
        val registry = extensions(ds)
        val store =
            cz.klucon.lumaframe.server.storage
                .ProviderMetadataStore(ds)
        val metadata =
            cz.klucon.lumaframe.server.extensions
                .ProviderMetadata(registry, store, { emptyList() })
        return cz.klucon.lumaframe.server.extensions.Identification(
            registry,
            store,
            cz.klucon.lumaframe.server.storage
                .RemoteImageStore(ds),
            metadata,
            { emptyList() },
            {},
            cz.klucon.lumaframe.server.storage
                .EpisodeMappingStore(ds),
        )
    }

    private fun extensions(ds: DataSource) =
        cz.klucon.lumaframe.server.extensions.ExtensionRegistry(
            emptyList(),
            cz.klucon.lumaframe.server.storage
                .ExtensionStore(ds),
            cz.klucon.lumaframe.server.platform.SecretBox
                .openOrCreate(kotlin.io.path.createTempDirectory("lumaframe-contract")),
            "test",
        )

    /** "GET /api/v1/…" from a route node (for example "/api/v1/admin/users/{id}/(method:GET)"). */
    private fun describe(route: RoutingNode): String? {
        val text = route.toString()
        val method = Regex("\\(method:(\\w+)\\)$").find(text)?.groupValues?.get(1) ?: return null
        // The rest of the path (`{path...}`) is the `{path}` parameter in the specification.
        val path = text.substringBefore("/(method:").ifEmpty { "/" }.replace("{...}", "{path}")
        return "$method $path"
    }

    @Test
    fun serverRoutesMatchSpecification() {
        val server = serverRoutes()
        val documented = specRoutes()
        assertEquals(emptySet(), server - documented, "Server routes are missing from the specification")
        assertEquals(emptySet(), documented - server, "The specification describes non-existent routes")
    }

    @Test
    fun specificationListsCsrfForModifyingSessions() {
        // the server rejects a modifying session request without X-CSRF-Token, the schema must say so
        val missing =
            map(spec["paths"]).flatMap { (path, ops) ->
                map(ops)
                    .filterKeys { it in methods && it != "get" }
                    .filter { (_, op) ->
                        val security = map(op)["security"] as? List<*> ?: emptyList<Any>()
                        security.any { map(it).containsKey("session") && !map(it).containsKey("csrf") }
                    }.map { (method, _) -> "${method.uppercase()} $path" }
            }
        assertEquals(emptyList(), missing, "Modifying session endpoints without csrf in security")
    }

    @Test
    fun dtosMatchSchemas() {
        val schemas = map(map(spec["components"])["schemas"])
        val dtos = serializableClasses().associate { it.simpleName to serializer(it).descriptor }
        assertEquals(dtos.keys.sorted(), schemas.keys.sorted(), "DTOs and schemas must match by name")
        for ((name, descriptor) in dtos) checkSchema(name, descriptor, map(schemas[name]))
    }

    private fun checkSchema(
        name: String,
        descriptor: SerialDescriptor,
        schema: Map<String, Any?>,
    ) {
        val properties = map(schema["properties"])
        val fields = (0 until descriptor.elementsCount).map { descriptor.getElementName(it) }
        assertEquals(fields.sorted(), properties.keys.sorted(), "$name: fields")
        // The server serializes responses whole (default values and null); in requests only fields without a default are required.
        val isRequest = name.endsWith("Request") || name == "AccessDto"
        val required = (0 until descriptor.elementsCount).filter { !isRequest || !descriptor.isElementOptional(it) }
        assertEquals(
            required.map { descriptor.getElementName(it) }.sorted(),
            (schema["required"] as List<*>? ?: emptyList<String>()).map { it.toString() }.sorted(),
            "$name: required fields",
        )
        for (i in 0 until descriptor.elementsCount) {
            val field = descriptor.getElementName(i)
            assertEquals(descriptor.getElementDescriptor(i).isNullable, isNullable(map(properties[field])), "$name.$field: nullability")
        }
    }

    private fun isNullable(property: Map<String, Any?>): Boolean {
        val type = property["type"]
        val oneOf = property["oneOf"] as List<*>?
        return (type is List<*> && "null" in type) || oneOf?.any { (it as? Map<*, *>)?.get("type") == "null" } == true
    }

    /** All classes with a generated serializer in the API package (searches for "X$$serializer" in the compiled classes). */
    private fun serializableClasses(): List<Class<*>> {
        val pkg = "cz/klucon/lumaframe/server/api"
        val dir =
            File(
                OverviewResponse::class.java.protectionDomain.codeSource.location
                    .toURI(),
            ).resolve(pkg)
        return dir
            .listFiles { f -> f.name.endsWith("\$\$serializer.class") }!!
            .map { Class.forName("cz.klucon.lumaframe.server.api." + it.name.removeSuffix("\$\$serializer.class")) }
    }

    @Test
    fun specificationIsPublished() =
        testApplication {
            application { lumaframeApi(ServerInfo("Test", "0", "id")) }
            val response = client.get("/api/v1/openapi.yaml")
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.bodyAsText().startsWith("# SPDX-License-Identifier"))
            assertTrue("application/yaml" in response.headers["Content-Type"].orEmpty())
        }
}
