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
import cz.klucon.lumaframe.server.storage.NotificationKind
import cz.klucon.lumaframe.server.storage.NotificationStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TaskSchedule
import cz.klucon.lumaframe.server.storage.TaskScheduler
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
    tasks.register("notifications", TaskSchedule.Every(NOTIFICATION_MINUTES)) {
        store.purge()
        val folders =
            listOf("config" to config.configDir, "cache" to config.cacheDir) +
                setup.libraries().flatMap { l -> l.libraryFolders.map { l.name to Path.of(it) } }
        checkDisks(store, SystemStatus.read(folders).disks)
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

/** Download results of one add-on: how many items were downloaded and which items newly failed. */
internal fun notifyDownloads(
    store: NotificationStore,
    addon: String,
    results: List<DownloadedItem>,
) {
    val count = results.sumOf { it.result.count }
    if (count > 0) store.notifyAdmins(NotificationKind.DOWNLOADED, addon, amount = count)
    results.forEach { (id, title, result) ->
        val key = "download:$id"
        if (result.ok) {
            store.resolved(key)
        } else {
            store.problem(key, NotificationKind.DOWNLOAD_FAILED, addon, listOfNotNull(title, result.message).joinToString(": "))
        }
    }
}
