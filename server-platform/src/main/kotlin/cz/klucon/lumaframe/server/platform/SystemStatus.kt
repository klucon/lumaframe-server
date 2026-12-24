/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path

/**
 * Usage of one storage (file system); [labels] describe the server folders on it
 * (for example "config", "cache", "media:movies") – without long technical paths.
 */
data class DiskUsage(
    val labels: List<String>,
    val totalBytes: Long,
    val freeBytes: Long,
)

/** Operational data of the server for the administration overview. */
data class SystemStatus(
    val uptimeSeconds: Long,
    val memoryUsedBytes: Long,
    val memoryMaxBytes: Long,
    val processors: Int,
    val disks: List<DiskUsage>,
) {
    companion object {
        private const val MILLIS = 1000

        /** Folders on the same file system are merged into one entry (one disk = one row). */
        fun read(paths: List<Pair<String, Path>>): SystemStatus {
            val runtime = Runtime.getRuntime()
            val disks =
                paths
                    .filter { Files.isDirectory(it.second) }
                    .mapNotNull { (label, p) -> runCatching { Files.getFileStore(p) to label }.getOrNull() }
                    .groupBy({ it.first }, { it.second })
                    .map { (store, labels) -> DiskUsage(labels.distinct(), store.totalSpace, store.usableSpace) }
                    .sortedBy { it.labels.first() }
            return SystemStatus(
                uptimeSeconds = ManagementFactory.getRuntimeMXBean().uptime / MILLIS,
                memoryUsedBytes = runtime.totalMemory() - runtime.freeMemory(),
                memoryMaxBytes = runtime.maxMemory(),
                processors = runtime.availableProcessors(),
                disks = disks,
            )
        }
    }
}
