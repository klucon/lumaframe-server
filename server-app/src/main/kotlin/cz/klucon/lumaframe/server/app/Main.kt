/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import cz.klucon.lumaframe.server.api.AdminContext
import cz.klucon.lumaframe.server.api.BackupContext
import cz.klucon.lumaframe.server.api.CatalogContext
import cz.klucon.lumaframe.server.api.LiveTvContext
import cz.klucon.lumaframe.server.api.PlayerExtras
import cz.klucon.lumaframe.server.api.RequestContext
import cz.klucon.lumaframe.server.api.SetupEnvironment
import cz.klucon.lumaframe.server.api.StreamletContext
import cz.klucon.lumaframe.server.api.WebhookService
import cz.klucon.lumaframe.server.api.lumaframeApi
import cz.klucon.lumaframe.server.auth.AdminService
import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.auth.SetupService
import cz.klucon.lumaframe.server.domain.ServerInfo
import cz.klucon.lumaframe.server.extensions.BuiltInExtensions
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.Identification
import cz.klucon.lumaframe.server.extensions.LibraryCheck
import cz.klucon.lumaframe.server.extensions.MetadataProvider
import cz.klucon.lumaframe.server.extensions.PeopleDetails
import cz.klucon.lumaframe.server.extensions.ProviderMetadata
import cz.klucon.lumaframe.server.extensions.RemoteImages
import cz.klucon.lumaframe.server.extensions.downloads.DownloadItems
import cz.klucon.lumaframe.server.extensions.lyrics.TrackLyrics
import cz.klucon.lumaframe.server.extensions.subtitles.SubtitleService
import cz.klucon.lumaframe.server.library.EmbeddedCovers
import cz.klucon.lumaframe.server.library.ImageService
import cz.klucon.lumaframe.server.library.LibraryScanner
import cz.klucon.lumaframe.server.library.LibraryWatcher
import cz.klucon.lumaframe.server.library.ProbeService
import cz.klucon.lumaframe.server.library.ScanService
import cz.klucon.lumaframe.server.library.renamer.MediaRenamer
import cz.klucon.lumaframe.server.library.writer.WriteProposals
import cz.klucon.lumaframe.server.platform.AppConfig
import cz.klucon.lumaframe.server.platform.FolderBrowser
import cz.klucon.lumaframe.server.platform.HostEnvironment
import cz.klucon.lumaframe.server.platform.MediaSigner
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.platform.ServerIdentity
import cz.klucon.lumaframe.server.platform.SetupCode
import cz.klucon.lumaframe.server.playback.EmbeddedSubtitles
import cz.klucon.lumaframe.server.playback.TranscodeManager
import cz.klucon.lumaframe.server.storage.AccountStore
import cz.klucon.lumaframe.server.storage.BookQueries
import cz.klucon.lumaframe.server.storage.CatalogQueries
import cz.klucon.lumaframe.server.storage.CatalogStore
import cz.klucon.lumaframe.server.storage.CheckQueries
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.EpisodeMappingStore
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.FavoriteStore
import cz.klucon.lumaframe.server.storage.FilmographyEntry
import cz.klucon.lumaframe.server.storage.FilmographyStore
import cz.klucon.lumaframe.server.storage.FolderQueries
import cz.klucon.lumaframe.server.storage.HealthQueries
import cz.klucon.lumaframe.server.storage.HistoryCleanup
import cz.klucon.lumaframe.server.storage.IgnoreStore
import cz.klucon.lumaframe.server.storage.JobQueue
import cz.klucon.lumaframe.server.storage.LibraryExportQueries
import cz.klucon.lumaframe.server.storage.LyricsStore
import cz.klucon.lumaframe.server.storage.MaintenanceSettings
import cz.klucon.lumaframe.server.storage.MediaManagerQueries
import cz.klucon.lumaframe.server.storage.MetadataHistoryStore
import cz.klucon.lumaframe.server.storage.NextUpQueries
import cz.klucon.lumaframe.server.storage.NotificationStore
import cz.klucon.lumaframe.server.storage.OverrideStore
import cz.klucon.lumaframe.server.storage.PersonStore
import cz.klucon.lumaframe.server.storage.PhoneBackupStore
import cz.klucon.lumaframe.server.storage.PlaybackHistoryStore
import cz.klucon.lumaframe.server.storage.PlaylistStore
import cz.klucon.lumaframe.server.storage.ProbeStore
import cz.klucon.lumaframe.server.storage.ProfileStore
import cz.klucon.lumaframe.server.storage.ProviderMetadataStore
import cz.klucon.lumaframe.server.storage.QueueQueries
import cz.klucon.lumaframe.server.storage.RandomQueries
import cz.klucon.lumaframe.server.storage.RemoteImageStore
import cz.klucon.lumaframe.server.storage.RenamePlanStore
import cz.klucon.lumaframe.server.storage.ScanStore
import cz.klucon.lumaframe.server.storage.SceneBookmarkStore
import cz.klucon.lumaframe.server.storage.SearchQueries
import cz.klucon.lumaframe.server.storage.ServerEventStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.SmartCollectionStore
import cz.klucon.lumaframe.server.storage.SubtitleStore
import cz.klucon.lumaframe.server.storage.TaskSchedule
import cz.klucon.lumaframe.server.storage.TaskScheduler
import cz.klucon.lumaframe.server.storage.TaskStore
import cz.klucon.lumaframe.server.storage.UserAdminStore
import cz.klucon.lumaframe.server.storage.UserDataStore
import cz.klucon.lumaframe.server.storage.WritePlanStore
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.LocalTime
import java.util.Properties

internal const val ATTEMPT_RETENTION_DAYS = 30L

private val log = LoggerFactory.getLogger("cz.klucon.lumaframe.server")

fun main(args: Array<String>) {
    val config = serverConfig(args.toList()) // administration commands (reset-password) end here
    prepareStart(config, readVersion()) // logging, a pending restore before the keys and the database are opened
    val identity = ServerIdentity.openOrCreate(config.configDir)
    val secrets = SecretBox.openOrCreate(config.configDir) // the secret key must exist from the first start
    val info = ServerInfo(name = "Lumaframe Server", version = readVersion(), serverId = identity.id)
    val (db, executed) = openDatabase(config, info.version)
    val recovered = JobQueue(db.dataSource).recoverStale()
    log.info("Lumaframe Server {} (id {}): {}", info.version, identity.id, config)
    log.info("Migrations {}, recovered tasks {}", executed, recovered)
    Runtime.getRuntime().addShutdownHook(Thread { db.close() })
    val accounts = AccountStore(db.dataSource)
    accounts.purgeExpired(keepAttempts = Duration.ofDays(ATTEMPT_RETENTION_DAYS))
    lateinit var setup: SetupService
    val auth = AuthService(accounts, setupCompleted = { setup.isCompleted() })
    val setupCode = SetupCode.openOrCreate(config.configDir)
    setup = SetupService(SetupStore(db.dataSource), auth, setupCode)
    if (!setup.isCompleted()) {
        log.info("Setup is not finished – open the setup wizard at {}", setupUrl(config))
        log.info("Setup code for creating the administrator: {} (also in {})", setupCode.value, config.configDir.resolve(SetupCode.FILE))
    }
    val context = RequestContext(config.trustedProxies)
    val environment =
        SetupEnvironment(
            config.port,
            config.bindAddress,
            config.publicUrl,
            FolderBrowser(excluded = listOfNotNull(config.configDir, config.cacheDir, addonDirectory())),
        )
    val admin = AdminService(UserAdminStore(db.dataSource), SetupStore(db.dataSource), auth)
    val profiles = ProfileService(ProfileStore(db.dataSource), SetupStore(db.dataSource), auth)
    val scans = startScans(db, setup.isCompleted())
    val tasks = TaskScheduler(TaskStore(db.dataSource), maintenance = MaintenanceSettings(SetupStore(db.dataSource))) // task scheduler
    val (extensions, identification) = startBackground(db, config, scans, extensions(db, secrets, info, admin), tasks)
    val addons = addonServices(db, config, extensions, USER_AGENT.format(info.version), tasks) // before the tasks start
    val downloads = downloadServices(db, extensions, addons.installed, scans, tasks)
    val catalog = catalogContext(db, config, extensions, identification, downloads, language = { admin.language() })
    catalog.notifications?.let { registerNotifications(it, tasks, SetupStore(db.dataSource), config, catalog.live, catalog.requests) }
    val updates = updateCheck(config, db, info.version, USER_AGENT.format(info.version), tasks) // before the scheduler starts
    // The backup registers its task before the scheduler starts.
    val backup = backupContext(db, config, info.version, tasks).also { startTasks(tasks, catalog, accounts, HistoryCleanup(db.dataSource)) }
    if (config.discovery) Discovery.start(config.port, info).also { Runtime.getRuntime().addShutdownHook(Thread(it::close)) }
    embeddedServer(Netty, port = config.port, host = config.bindAddress) {
        lumaframeApi(
            info,
            db::isHealthy,
            auth,
            context,
            setup to environment,
            admin to adminContext(info, config, environment, db, tasks, updates, webhooks(db, info, catalog), backup),
            profiles,
            scans,
            catalog,
            webResources = "web",
            extensions = extensions,
            catalogs = addons.catalogs,
            addons = addons.installed,
            addonUpdates = addons.updates,
        )
    }.start(wait = true)
}

private fun adminContext(
    info: ServerInfo,
    config: AppConfig,
    environment: SetupEnvironment,
    db: Database,
    tasks: TaskScheduler,
    updates: UpdateCheck?,
    webhooks: WebhookService,
    backup: BackupContext,
) = AdminContext(
    info,
    environment,
    config.trustedProxies.map { it.toString() },
    listOf("config" to config.configDir, "cache" to config.cacheDir),
    tasks = tasks,
    databaseHealthy = db::isHealthy,
    events = ServerEventStore(db.dataSource).also { it.started(info.version) },
    update = { updates?.available() },
    webhooks = webhooks,
    backup = backup,
    devices =
        cz.klucon.lumaframe.server.storage
            .DeviceStore(db.dataSource),
)

/** Live TV tasks (guide, nightly source check) and starting the scheduler. */
private fun startTasks(
    tasks: TaskScheduler,
    catalog: CatalogContext,
    accounts: AccountStore,
    history: HistoryCleanup,
) {
    registerSessionCleanup(tasks, accounts, history)
    catalog.live?.let { live ->
        registerRecordings(live, catalog.notifications, tasks)
        tasks.register("live-guide", TaskSchedule.Every(LIVE_GUIDE_MINUTES)) { p ->
            EventText.of(
                "task.live-guide",
                "{count} programmes",
                "count" to live.guide.refreshAll(p::report),
            )
        }
        tasks.register(
            "live-check",
            TaskSchedule.Daily(LocalTime.of(LIVE_CHECK_HOUR, 0)),
            heavy = true,
        ) { p -> EventText.of("task.live-check", "{count} sources", "count" to live.checker.checkAll(p::report)) }
    }
    // Intros and end credits: only new episodes, at most a few hours a day.
    catalog.extras?.let { extras ->
        tasks.register("segments", TaskSchedule.Daily(LocalTime.of(SEGMENTS_HOUR, 0)), heavy = true) { p ->
            extras.previews.cleanUp()
            val (files, found) = extras.scanner.scanAll(p::report)
            EventText.of("task.segments", "{episodes} episodes, {segments} segments found", "episodes" to files, "segments" to found)
        }
    }
    // Media check: rename proposals based on templates; nothing is applied without acceptance in the administration.
    catalog.renamer?.let { r ->
        tasks.register(
            "media-check",
            TaskSchedule.Daily(LocalTime.of(MEDIA_CHECK_HOUR, 0)),
            heavy = true,
        ) { p ->
            val renames = r.checkAll(p::report)
            val writes = catalog.writeProposals?.checkAll() ?: 0
            EventText.of("task.media-check", "rename {rename}, NFO and images {write} titles", "rename" to renames, "write" to writes)
        }
        // Inbox: new identified files in the inbox folder get a filing proposal.
        tasks.register("inbox", TaskSchedule.Every(INBOX_MINUTES)) {
            EventText.of(
                "task.inbox",
                "file {count} titles",
                "count" to r.checkInboxes(),
            )
        }
    }
    tasks.start()
}

/** Default schedules of the scheduled tasks; the administrator changes them in Administration → Scheduled tasks. */
private const val LIVE_GUIDE_MINUTES = 6 * 60L
private const val LIBRARY_SCAN_MINUTES = 6 * 60L
private const val METADATA_MINUTES = 6 * 60L
private const val LIVE_CHECK_HOUR = 3
private const val MEDIA_CHECK_HOUR = 4
private const val SEGMENTS_HOUR = 0
private const val INBOX_MINUTES = 10L

/** Server User-Agent for add-ons and add-on sources (MusicBrainz asks for an application identification with contact). */
private const val USER_AGENT = "LumaframeServer/%s (+https://github.com/klucon/lumaframe-server)"

/** Built-in add-ons; disabled after installation, they send nothing until enabled. */
private fun extensions(
    db: Database,
    secrets: SecretBox,
    info: ServerInfo,
    admin: AdminService,
) = ExtensionRegistry(
    BuiltInExtensions.all(),
    ExtensionStore(db.dataSource),
    secrets,
    USER_AGENT.format(info.version),
    admin.metadata::locale,
)

private fun setupUrl(config: AppConfig): String {
    val host = HostEnvironment.detect()
    return config.publicUrl
        ?: if (host.inContainer) {
            "http://<computer IP>:<port>/ (port according to the mapping in compose.yaml, ${config.port} inside the container)"
        } else {
            host.networkAddresses
                .firstOrNull()
                ?.let { "http://${if (':' in it) "[$it]" else it}:${config.port}/" }
                ?: "port ${config.port}"
        }
}

private fun readVersion(): String {
    val props = Properties()
    object {}.javaClass.getResourceAsStream("/lumaframe-version.properties")?.use(props::load)
    return props.getProperty("version", "unknown")
}

private const val SCANNER_VERSION_KEY = "catalog.scannerVersion"

/** Scan worker; once setup is finished, libraries that have never been scanned are scanned. */
private fun startScans(
    db: Database,
    setupCompleted: Boolean,
): ScanService {
    val catalog = CatalogStore(db.dataSource)
    val scanStore = ScanStore(db.dataSource)
    val setupStore = SetupStore(db.dataSource)
    val scans = ScanService(catalog, scanStore, JobQueue(db.dataSource), LibraryScanner(catalog, scanStore, setupStore))
    scans.start()
    if (setupCompleted) {
        val ids = setupStore.libraries().map { it.id }
        // A new scanner version (for example more metadata) = a one-time rescan of all libraries after a server update.
        if (setupStore.setting(SCANNER_VERSION_KEY) != ScanService.SCANNER_VERSION.toString()) {
            ids.forEach { scans.request(it) }
            setupStore.setSetting(SCANNER_VERSION_KEY, ScanService.SCANNER_VERSION.toString())
        } else {
            scans.scanNeverScanned(ids)
        }
    }
    return scans
}

/** Catalog reading, images, health check and watch status for the API. */
private fun catalogContext(
    db: Database,
    config: AppConfig,
    extensions: ExtensionRegistry,
    identification: Identification,
    downloads: DownloadItems,
    language: () -> String,
    transcodes: TranscodeManager? = transcodes(config),
) = CatalogContext(
    CatalogQueries(db.dataSource),
    ImageService(config.cacheDir, covers = EmbeddedCovers(config.cacheDir, config.ffmpeg)),
    language,
    HealthQueries(db.dataSource),
    UserDataStore(db.dataSource),
    transcodes,
    config.ffprobe,
    FolderQueries(db.dataSource),
    QueueQueries(db.dataSource),
    SearchQueries(db.dataSource),
    EmbeddedSubtitles(config.ffmpeg, config.cacheDir),
    history = PlaybackHistoryStore(db.dataSource),
    nextUp = NextUpQueries(db.dataSource),
    remoteImages = RemoteImageStore(db.dataSource),
    people = PersonStore(db.dataSource),
    random = RandomQueries(db.dataSource),
    books = BookQueries(db.dataSource),
    live = LiveTvContext.create(extensions, db.dataSource, config.ffmpeg, config.cacheDir, config.ffprobe),
    favorites = FavoriteStore(db.dataSource),
    bookmarks = SceneBookmarkStore(db.dataSource),
    phoneBackup = PhoneBackupStore(db.dataSource),
    notifications = NotificationStore(db.dataSource),
    lyrics = TrackLyrics(extensions, LyricsStore(db.dataSource), config.ffprobe),
    playlists = PlaylistStore(db.dataSource),
    extras = PlayerExtras.create(db.dataSource, config.ffmpeg, config.cacheDir),
    collections = SmartCollectionStore(db.dataSource),
    filmographies = FilmographyStore(db.dataSource),
    filmography = { provider, id -> filmography(extensions, provider, id) },
    mediaManager = MediaManagerQueries(db.dataSource),
    identification = identification,
    // New subtitles next to a video are picked up by folder watching (LibraryWatcher), which rescans the title folder.
    subtitles = SubtitleService(extensions, SubtitleStore(db.dataSource), { SetupStore(db.dataSource).libraries() }),
    downloads = downloads,
    overrides = OverrideStore(db.dataSource),
    metadataHistory = MetadataHistoryStore(db.dataSource),
    libraryExport = LibraryExportQueries(db.dataSource),
    offline = offline(transcodes, config, MaintenanceSettings(SetupStore(db.dataSource))::offlineAllowed),
    mediaWriter = mediaWriter(db, config),
    writePlans = WritePlanStore(db.dataSource),
    renamer = MediaRenamer(RenamePlanStore(db.dataSource)),
    writeProposals = writeProposals(db, config),
    renamePlans = RenamePlanStore(db.dataSource),
    libraryCheck =
        LibraryCheck(
            extensions,
            CheckQueries(db.dataSource),
            HealthQueries(db.dataSource),
            IgnoreStore(db.dataSource),
            { SetupStore(db.dataSource).libraries() },
        ),
    streamlet =
        StreamletContext(
            MediaSigner.openOrCreate(config.configDir),
            config.publicUrl,
            cz.klucon.lumaframe.server.storage
                .StreamletQueries(db.dataSource),
            RequestContext(config.trustedProxies)::isHttps,
        ),
)

/** Full filmography of a person from the [provider] add-on (metadata language and titles); null = the add-on does not provide it. */
private fun filmography(
    extensions: ExtensionRegistry,
    provider: String,
    id: String,
): Pair<String, List<FilmographyEntry>>? =
    extensions
        .active(MetadataProvider::class.java, null)
        .firstOrNull { (p, ctx) -> p.manifest.id == provider && p.peopleEnabled(ctx) }
        ?.let { (p, ctx) ->
            extensions.call(p, EventText.of("addon.op.filmography", "Filmography")) { p.filmography(id, ctx) }?.let {
                ctx.language to
                    it
            }
        }

/** NFO and image proposals from the Media check. */
private fun writeProposals(
    db: Database,
    config: AppConfig,
) = WriteProposals(
    mediaWriter(db, config),
    WritePlanStore(db.dataSource),
    RenamePlanStore(db.dataSource).proposals,
    config.configDir.resolve("backups/media-manager"),
)

/** Change watching and technical analysis; new files are analysed right after the scan. */
private fun startBackground(
    db: Database,
    config: AppConfig,
    scans: ScanService,
    extensions: ExtensionRegistry,
    tasks: TaskScheduler,
): Pair<ExtensionRegistry, Identification> {
    LibraryWatcher(scans, { SetupStore(db.dataSource).libraries() }).start()
    tasks.register("library-scan", TaskSchedule.Every(LIBRARY_SCAN_MINUTES), heavy = true) {
        val all = SetupStore(db.dataSource).libraries()
        all.forEach { scans.request(it.id) }
        EventText.of("task.library-scan", "{count} libraries", "count" to all.size)
    }
    val probe = ProbeService(ProbeStore(db.dataSource), config.ffprobe).also { it.start() }
    // Images from add-ons only where there is neither an image in the folder nor one embedded in the file.
    val covers = EmbeddedCovers(config.cacheDir, config.ffmpeg)
    val remote =
        RemoteImages(extensions, RemoteImageStore(db.dataSource), {
            SetupStore(db.dataSource).libraries()
        }, { covers.resolve(it) != null }, config.cacheDir)
    remote.start()
    val people = PeopleDetails(extensions, PersonStore(db.dataSource), config.cacheDir)
    people.start()
    val metadata =
        ProviderMetadata(
            extensions,
            ProviderMetadataStore(db.dataSource),
            { SetupStore(db.dataSource).libraries() },
            PersonStore(db.dataSource),
            people::wake,
        )
    metadata.start()
    scans.onScanned = {
        probe.wake()
        remote.wake()
        metadata.wake()
    }
    tasks.register("metadata", TaskSchedule.Every(METADATA_MINUTES)) {
        metadata.wake()
        remote.wake()
        people.wake()
        EventText.of("task.metadata", "started in the background")
    }
    val libraries = { SetupStore(db.dataSource).libraries() }
    val identification =
        Identification(
            extensions,
            ProviderMetadataStore(db.dataSource),
            RemoteImageStore(db.dataSource),
            metadata,
            libraries,
            remote::wake,
            EpisodeMappingStore(db.dataSource),
        )
    return extensions to identification
}
