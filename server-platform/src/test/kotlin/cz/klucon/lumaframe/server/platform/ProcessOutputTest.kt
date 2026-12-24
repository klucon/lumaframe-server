/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProcessOutputTest {
    @Test
    fun outputOfFinishedProcess() {
        val r = ProcessOutput.read(ProcessBuilder("sh", "-c", "echo ahoj").start(), 10)
        assertTrue(r.ok)
        assertEquals("ahoj\n", r.text())
    }

    @Test
    fun hangingProcessEndsAfterLimit() {
        // a process with an open output must not block the thread longer than the limit
        val start = System.nanoTime()
        val r = ProcessOutput.read(ProcessBuilder("sh", "-c", "echo zacatek; exec sleep 60").start(), 1)
        assertFalse(r.finished)
        assertTrue((System.nanoTime() - start) / 1_000_000_000 < 15)
    }
}
