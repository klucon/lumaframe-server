/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import cz.klucon.lumaframe.server.extensions.ExtensionCatalogs
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.downloads.DownloadItems
import cz.klucon.lumaframe.server.extensions.downloads.DownloadRunner
import cz.klucon.lumaframe.server.extensions.external.AddonRuntime
import cz.klucon.lumaframe.server.extensions.external.AddonUpdates
import cz.klucon.lumaframe.server.extensions.external.InstalledAddons
import cz.klucon.lumaframe.server.library.ScanService
import cz.klucon.lumaframe.server.platform.AppConfig
import cz.klucon.lumaframe.server.storage.AddonItemStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.ExtensionSourceStore
import cz.klucon.lumaframe.server.storage.NotificationStore
import cz.klucon.lumaframe.server.storage.ServerEventStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TaskSchedule
import cz.klucon.lumaframe.server.storage.TaskScheduler
import java.nio.file.Path
import java.time.LocalTime

internal fun addonDirectory(): Path? =
    System
        .getenv("LUMAFRAME_ADDON_DIRECTORY")
        ?.takeIf { it.isNotBlank() }
        ?.let { Path.of(it).toAbsolutePath().normalize() }

internal fun installedAddons(
    config: AppConfig,
    extensions: ExtensionRegistry,
    events: (EventText) -> Unit = {},
): InstalledAddons? {
    val addons =
        addonDirectory()?.let { directory ->
            InstalledAddons(
                directory,
                config.configDir.resolve("addon-keys"),
                AddonRuntime(directory.resolve("runtime.sock")),
                events = events,
            ).also { installed -> installed.load(extensions) }
        }
    Runtime.getRuntime().addShutdownHook(Thread { extensions.closeExternal() })
    return addons
}

/** Catalog sources, isolated add-ons and their updates. */
internal data class AddonServices(
    val catalogs: ExtensionCatalogs,
    val installed: InstalledAddons?,
    val updates: AddonUpdates?,
)

/** Builds the add-on services and registers the daily Add-on updates task (only with the add-on runner). */
internal fun addonServices(
    db: Database,
    config: AppConfig,
    extensions: ExtensionRegistry,
    userAgent: String,
    tasks: TaskScheduler,
): AddonServices {
    val catalogs = ExtensionCatalogs(ExtensionSourceStore(db.dataSource), userAgent)
    // The official catalog is built in; the first download runs in the background so that the start does not wait
    // for the network (an error stays with the source; the daily Add-on updates task and Refresh try again).
    catalogs.ensureOfficial()?.let { official ->
        Thread.ofVirtual().name("official-catalog").start { runCatching { catalogs.refresh(official.id) } }
    }
    val serverEvents = ServerEventStore(db.dataSource)
    val installed = installedAddons(config, extensions) { serverEvents.record("addon", it) }
    val updates = installed?.let { AddonUpdates(catalogs, extensions, it, SetupStore(db.dataSource)) }
    updates?.let { u ->
        tasks.register("addon-updates", TaskSchedule.Daily(LocalTime.of(ADDON_UPDATE_HOUR, 0))) {
            val status = u.check()
            EventText.of(
                "task.addon-updates",
                "updated {updated}, awaiting confirmation {waiting}",
                "updated" to status.updated.size,
                "waiting" to status.updates.count { it.needsConsent },
            )
        }
    }
    return AddonServices(catalogs, installed, updates)
}

/**
 * Add-on download items and the Downloads task: every 15 minutes it downloads the items whose check interval has
 * elapsed and rescans folders with new files. The runner gets write access to the folders of the enabled items.
 */
internal fun downloadServices(
    db: Database,
    extensions: ExtensionRegistry,
    installed: InstalledAddons?,
    scans: ScanService,
    tasks: TaskScheduler,
): DownloadItems {
    val store = AddonItemStore(db.dataSource)
    val items = DownloadItems(extensions, store) { SetupStore(db.dataSource).libraries() }

    // The libraries with a folder of the add-on (a download is scanned there and its notification leads there).
    fun librariesOf(folders: List<String>): List<Long> {
        val paths = folders.map { Path.of(it) }
        return SetupStore(db.dataSource)
            .libraries()
            .filter { lib -> lib.libraryFolders.any { f -> paths.any { it.startsWith(Path.of(f)) } } }
            .map { it.id }
    }
    lateinit var runner: DownloadRunner
    runner =
        DownloadRunner(extensions, items, store, { folders -> librariesOf(folders).forEach(scans::request) }, onResults = {
            id,
            addon,
            results,
            ->
            notifyDownloads(NotificationStore(db.dataSource), addon, results, id, librariesOf(runner.folders(id)).firstOrNull())
        })
    installed?.runtime?.folders = runner::folders
    tasks.register("downloads", TaskSchedule.Every(DOWNLOAD_MINUTES)) { p ->
        runner.run(p).let {
            EventText.of(
                "task.downloads",
                "items {items}, downloaded {downloaded}, errors {failed}",
                "items" to it.items,
                "downloaded" to it.downloaded,
                "failed" to it.failed,
            )
        }
    }
    items.trigger = { tasks.runNow("downloads") }
    return items
}

private const val DOWNLOAD_MINUTES = 15L

/** Add-on update check at 5:00, after the nightly tasks. */
private const val ADDON_UPDATE_HOUR = 5
