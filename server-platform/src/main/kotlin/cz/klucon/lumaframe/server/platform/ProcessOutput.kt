/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Output of an external process (FFmpeg, ffprobe) read with a time limit. */
data class ProcessResult(
    val output: ByteArray,
    val finished: Boolean,
    val exitCode: Int?,
) {
    val ok: Boolean get() = finished && exitCode == 0

    fun text(): String = output.toString(Charsets.UTF_8)

    override fun equals(other: Any?) =
        other is ProcessResult && output.contentEquals(other.output) && finished == other.finished && exitCode == other.exitCode

    override fun hashCode() = 31 * (31 * output.contentHashCode() + finished.hashCode()) + (exitCode ?: -1)
}

object ProcessOutput {
    /**
     * Reads the standard output of [process] while waiting for it: the [timeoutSeconds] limit also applies to a process
     * that hangs with its output open. After the limit the process is killed; at most [maxBytes] are read.
     */
    fun read(
        process: Process,
        timeoutSeconds: Long,
        maxBytes: Int = Int.MAX_VALUE,
    ): ProcessResult {
        val reader = CompletableFuture.supplyAsync { process.inputStream.use { it.readNBytes(maxBytes) } }
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        val output = runCatching { reader.get(GRACE_SECONDS, TimeUnit.SECONDS) }.getOrDefault(ByteArray(0))
        return ProcessResult(output, finished, if (finished) process.exitValue() else null)
    }

    private const val GRACE_SECONDS = 5L
}
