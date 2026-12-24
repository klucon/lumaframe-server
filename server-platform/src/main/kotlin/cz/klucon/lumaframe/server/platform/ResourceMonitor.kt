/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import java.nio.file.Files
import java.nio.file.Path

/** Actual resource usage of the server (the whole container including ffmpeg), not just Java memory. */
data class ResourceUsage(
    /** Memory the server really holds (container without the file cache; outside a container the process RSS). */
    val memoryUsedBytes: Long,
    /** File cache in the container (media reads) – the system frees it when needed; 0 = unknown. */
    val memoryCacheBytes: Long,
    /** Container memory limit; without a limit, the computer's RAM. */
    val memoryLimitBytes: Long,
    val memoryLimited: Boolean,
    /** Computer RAM: used and total (null = unknown). */
    val hostMemoryUsedBytes: Long?,
    val hostMemoryTotalBytes: Long?,
    /** Processor load caused by the server (all its processes) in % of all cores; null = unknown. */
    val cpuPercent: Double?,
    /** System load over the last minute (load average); null = unknown. */
    val loadAverage: Double?,
)

/**
 * Reads resources from cgroup (v2, otherwise v1) and /proc. The processor is measured as the difference in consumed
 * time between two reads: the dashboard refreshes every 10 s, so it is the average over the last 10 s; the first read
 * (or one after a long pause) measures briefly for 300 ms.
 */
class ResourceMonitor(
    private val root: Path = Path.of("/"),
    private val processors: Int = Runtime.getRuntime().availableProcessors(),
) {
    private class Sample(
        val usageMicros: Long,
        val nanos: Long,
    )

    @Volatile private var last: Sample? = null

    fun read(): ResourceUsage {
        val memory = cgroupMemory() ?: processMemory()
        val host = hostMemory()
        val limit = memory.third?.takeIf { it > 0 && (host == null || it < host.second) }
        return ResourceUsage(
            memoryUsedBytes = memory.first,
            memoryCacheBytes = memory.second,
            memoryLimitBytes = limit ?: host?.second ?: Runtime.getRuntime().maxMemory(),
            memoryLimited = limit != null,
            hostMemoryUsedBytes = host?.first,
            hostMemoryTotalBytes = host?.second,
            cpuPercent = cpuPercent(),
            loadAverage = text("proc/loadavg")?.substringBefore(' ')?.toDoubleOrNull(),
        )
    }

    /** (held memory, file cache, limit or null) from cgroup v2, otherwise v1; null = outside a cgroup. */
    private fun cgroupMemory(): Triple<Long, Long, Long?>? =
        number("sys/fs/cgroup/memory.current")?.let { current ->
            val stat = stat("sys/fs/cgroup/memory.stat")
            val cache = stat["file"] ?: 0
            Triple(stat["anon"] ?: (current - cache), cache, number("sys/fs/cgroup/memory.max"))
        } ?: number("sys/fs/cgroup/memory/memory.usage_in_bytes")?.let { usage ->
            val stat = stat("sys/fs/cgroup/memory/memory.stat")
            val cache = stat["total_cache"] ?: stat["cache"] ?: 0
            Triple(stat["total_rss"] ?: stat["rss"] ?: (usage - cache), cache, number("sys/fs/cgroup/memory/memory.limit_in_bytes"))
        }

    private fun processMemory(): Triple<Long, Long, Long?> {
        val rss =
            text("proc/self/status")
                ?.lineSequence()
                ?.firstOrNull { it.startsWith("VmRSS:") }
                ?.let {
                    KB
                        .find(it)
                        ?.value
                        ?.toLongOrNull()
                        ?.times(KIB)
                }
        return Triple(rss ?: Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }, 0, null)
    }

    /** (used, total) from /proc/meminfo. */
    private fun hostMemory(): Pair<Long, Long>? {
        val info = stat("proc/meminfo", suffix = ":")
        val total = info["MemTotal"]
        val available = info["MemAvailable"]
        return if (total == null || available == null) null else (total - available) * KIB to total * KIB
    }

    private fun cpuPercent(): Double? {
        val now = cpuSample() ?: return null
        val previous =
            last?.takeIf { now.nanos - it.nanos in 1..STALE_NANOS }
                ?: now.also { Thread.sleep(SHORT_MS) }
        val current = if (previous === now) cpuSample() ?: now else now
        last = current
        val elapsedMicros = (current.nanos - previous.nanos) / NANOS_PER_MICRO
        return if (elapsedMicros <= 0) {
            null
        } else {
            ((current.usageMicros - previous.usageMicros) * PERCENT / (elapsedMicros.toDouble() * processors)).coerceIn(0.0, PERCENT)
        }
    }

    /** Processor time consumed by the server (µs): cgroup v2, v1, otherwise the process with its children. */
    private fun cpuSample(): Sample? {
        val usage =
            stat("sys/fs/cgroup/cpu.stat")["usage_usec"]
                ?: number("sys/fs/cgroup/cpuacct/cpuacct.usage")?.div(NANOS_PER_MICRO)
                ?: processCpuMicros()
                ?: return null
        return Sample(usage, System.nanoTime())
    }

    /** utime + stime + cutime + cstime z /proc/self/stat (tiky po 10 ms). */
    private fun processCpuMicros(): Long? {
        val fields =
            text("proc/self/stat")
                ?.substringAfterLast(')')
                ?.trim()
                ?.split(' ')
                .orEmpty()
        val ticks = (UTIME..CSTIME).map { fields.getOrNull(it)?.toLongOrNull() }
        return if (ticks.any { it == null }) null else ticks.sumOf { it!! } * MICROS_PER_TICK
    }

    private fun text(rel: String): String? = runCatching { Files.readString(root.resolve(rel)) }.getOrNull()

    /** A numeric file; "max" (no limit) = null. */
    private fun number(rel: String): Long? = text(rel)?.trim()?.toLongOrNull()

    private fun stat(
        rel: String,
        suffix: String = "",
    ): Map<String, Long> =
        text(rel)
            ?.lineSequence()
            ?.mapNotNull { line ->
                val parts = line.trim().split(WHITESPACE)
                parts.getOrNull(1)?.toLongOrNull()?.let { parts[0].removeSuffix(suffix) to it }
            }?.toMap()
            .orEmpty()

    private companion object {
        const val KIB = 1024L
        const val PERCENT = 100.0
        const val SHORT_MS = 300L
        const val NANOS_PER_MICRO = 1000L
        const val STALE_NANOS = 300_000_000_000L
        const val MICROS_PER_TICK = 10_000L

        // fields of /proc/<pid>/stat after the process name: utime is the 12th, cstime the 15th (from 0 after cutting off pid and name)
        const val UTIME = 11
        const val CSTIME = 14
        val KB = Regex("\\d+")
        val WHITESPACE = Regex("\\s+")
    }
}
