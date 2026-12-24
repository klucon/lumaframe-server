/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ResourceMonitorTest {
    private val root = createTempDirectory("lumaframe-res")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively() // only the test's own temporary folder
    }

    private fun write(
        rel: String,
        text: String,
    ) {
        val p: Path = root.resolve(rel)
        Files.createDirectories(p.parent)
        Files.writeString(p, text)
    }

    private fun host() {
        write("proc/meminfo", "MemTotal:       32000000 kB\nMemFree:  1000 kB\nMemAvailable:   24000000 kB\n")
        write("proc/loadavg", "2.66 2.53 2.75 2/3486 1101\n")
    }

    @Test
    fun containerWithoutLimitAgainstHostRam() {
        host()
        write("sys/fs/cgroup/memory.current", "2598805504\n")
        write("sys/fs/cgroup/memory.max", "max\n")
        write("sys/fs/cgroup/memory.stat", "anon 295157760\nfile 2251550720\ninactive_file 0\n")
        write("sys/fs/cgroup/cpu.stat", "usage_usec 1000000\nuser_usec 1\n")
        val u = ResourceMonitor(root, processors = 8).read()
        assertEquals(295157760, u.memoryUsedBytes, "without the file cache")
        assertEquals(2251550720, u.memoryCacheBytes)
        assertFalse(u.memoryLimited)
        assertEquals(32000000L * 1024, u.memoryLimitBytes, "no limit = computer RAM")
        assertEquals(8000000L * 1024, u.hostMemoryUsedBytes)
        assertEquals(2.66, u.loadAverage)
        assertEquals(0.0, u.cpuPercent, "the file did not change between reads")
    }

    @Test
    fun containerLimitAndCpu() {
        host()
        write("sys/fs/cgroup/memory.current", "600000000\n")
        write("sys/fs/cgroup/memory.max", "1073741824\n")
        write("sys/fs/cgroup/memory.stat", "anon 500000000\nfile 100000000\n")
        write("sys/fs/cgroup/cpu.stat", "usage_usec 1000000\n")
        val monitor = ResourceMonitor(root, processors = 2)
        monitor.read()
        Thread.sleep(200)
        write("sys/fs/cgroup/cpu.stat", "usage_usec 1200000\n") // 0.2 s of CPU in ~0.2 s on 2 cores ≈ 50 %
        val u = monitor.read()
        assertTrue(u.memoryLimited)
        assertEquals(1073741824, u.memoryLimitBytes)
        assertTrue(u.cpuPercent!! in 20.0..60.0, "procesor ${u.cpuPercent}")
    }
}
