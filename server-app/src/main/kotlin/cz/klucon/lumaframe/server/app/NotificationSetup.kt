/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import cz.klucon.lumaframe.server.api.LiveTvContext
import cz.klucon.lumaframe.server.extensions.downloads.DownloadedItem
import cz.klucon.lumaframe.server.platform.AppConfig
import cz.klucon.lumaframe.server.platform.DiskUsage
import cz.klucon.lumaframe.server.platform.SystemStatus
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.MediaRequestStore
import cz.klucon.lumaframe.server.storage.NotificationKind
import cz.klucon.lumaframe.server.storage.NotificationLink
import cz.klucon.lumaframe.server.storage.NotificationStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TaskSchedule
import cz.klucon.lumaframe.server.storage.TaskScheduler
import java.nio.file.Files
import java.nio.file.Path

private const val NOTIFICATION_MINUTES = 10L
private const val GIB = 1024L * 1024 * 1024
private const val LOW_PERCENT = 5
private const val LOW_MAX_BYTES = 50 * GIB
private const val PERCENT = 100

/** Notifications task: new episodes and disk space; task and live TV problems are recorded when they happen. */
internal fun registerNotifications(
    store: NotificationStore,
    tasks: TaskScheduler,
    setup: SetupStore,
    config: AppConfig,
    live: LiveTvContext?,
    requests: MediaRequestStore? = null,
) {
    tasks.onFinished = { key, ok, message ->
        if (ok) store.resolved("task:$key") else store.problem("task:$key", NotificationKind.TASK_FAILED, key, message)
    }
    live?.outages?.onChange = { provider, out ->
        val name =
            live.service
                .addons()
                .firstOrNull { it.id == provider }
                ?.name ?: provider
        if (out) store.problem("live:$provider", NotificationKind.LIVE_OUTAGE, name) else store.resolved("live:$provider")
    }
    val seen = mutableSetOf<Path>()
    tasks.register("notifications", TaskSchedule.Every(NOTIFICATION_MINUTES)) {
        store.purge()
        val folders =
            listOf("config" to config.configDir, "cache" to config.cacheDir) +
                setup.libraries().flatMap { l -> l.libraryFolders.map { l.name to Path.of(it) } }
        checkDisks(store, SystemStatus.read(folders).disks)
        checkFolders(store, folders, seen)
        // Requests whose title appeared in the library are done by themselves.
        requests?.fulfil()?.forEach { store.notifyUser(it.userId, NotificationKind.REQUEST_ANSWERED, it.title, "done") }
        EventText.of("task.notifications", "new episodes: {count} notifications", "count" to store.announceEpisodes())
    }
}

/** Low disk space: below 5 % of the disk but at most 50 GB; the problem ends only with a one-fifth margin so the state does not flap. */
internal fun checkDisks(
    store: NotificationStore,
    disks: List<DiskUsage>,
) = disks.forEach { disk ->
    val limit = minOf(disk.totalBytes * LOW_PERCENT / PERCENT, LOW_MAX_BYTES)
    val key = "disk:" + disk.labels.sorted().first()
    when {
        disk.freeBytes < limit ->
            store.problem(key, NotificationKind.DISK_LOW, disk.labels.joinToString(", "), "${disk.freeBytes / GIB} GB")
        disk.freeBytes > limit + limit / 5 -> store.resolved(key)
    }
}

/**
 * Unavailable folders (a disconnected disk): the folder is missing, cannot be read, or was not empty and suddenly is (an empty
 * mount point). A folder that was always empty (a new library) is fine. [seen] = folders seen non-empty since the start.
 */
internal fun checkFolders(
    store: NotificationStore,
    folders: List<Pair<String, Path>>,
    seen: MutableSet<Path>,
) = folders.forEach { (name, folder) ->
    val key = "folder:$folder"
    if (folderUnavailable(folder, seen)) {
        store.problem(key, NotificationKind.FOLDER_MISSING, name, folder.toString())
    } else {
        store.resolved(key)
    }
}

/** The folder is unavailable (see [checkFolders]); a non-empty folder is added to [seen]. */
internal fun folderUnavailable(
    folder: Path,
    seen: MutableSet<Path>,
): Boolean {
    val readable = Files.isDirectory(folder) && Files.isReadable(folder)
    val empty = readable && runCatching { Files.list(folder).use { it.findFirst().isEmpty } }.getOrDefault(true)
    if (readable && !empty) seen.add(folder)
    return !readable || (empty && folder in seen)
}

/**
 * Download results of one add-on: how many items were downloaded and which items newly failed. The download leads to
 * [library] (where the add-on downloads, sorted by date added), a failure to the page of the add-on [addonId].
 */
internal fun notifyDownloads(
    store: NotificationStore,
    addon: String,
    results: List<DownloadedItem>,
    addonId: String? = null,
    library: Long? = null,
) {
    val count = results.sumOf { it.result.count }
    if (count > 0) store.notifyAdmins(NotificationKind.DOWNLOADED, addon, amount = count, link = NotificationLink(library, addonId))
    results.forEach { (id, title, result) ->
        val key = "download:$id"
        if (result.ok) {
            store.resolved(key)
        } else {
            val detail = listOfNotNull(title, result.message).joinToString(": ")
            store.problem(key, NotificationKind.DOWNLOAD_FAILED, addon, detail, NotificationLink(extensionId = addonId))
        }
    }
}
