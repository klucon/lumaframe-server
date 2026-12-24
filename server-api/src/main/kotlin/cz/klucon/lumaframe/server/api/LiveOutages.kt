/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.playback.LiveStream
import org.slf4j.LoggerFactory

/**
 * A live TV provider outage based on what happens to viewers: [minStations] different channels of it failed to start
 * within [windowMillis] and none played in the meantime. Only sources that broadcast at the last check count.
 * The server does not probe the provider by itself for this.
 */
class LiveOutages(
    private val minStations: Int = MIN_STATIONS,
    private val windowMillis: Long = WINDOW_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = LoggerFactory.getLogger(LiveOutages::class.java)
    private val failures = mutableMapOf<String, MutableMap<String, Long>>()
    private val playing = mutableMapOf<String, Boolean>()

    /** A provider state change: (provider, outage ongoing). */
    @Volatile var onChange: (String, Boolean) -> Unit = { _, _ -> }

    /** The result of starting a stream. A viewer who moved elsewhere meanwhile and a source that did not broadcast before do not count. */
    fun started(
        stream: LiveStream,
        playing: Boolean,
    ) = when {
        playing -> ok(stream.provider)
        stream.expected && stream.viewerCount > 0 -> failed(stream.provider, stream.key)
        else -> Unit
    }

    /** The channel [station] of the provider [provider] failed to start for a viewer. */
    fun failed(
        provider: String,
        station: String,
    ) {
        val out =
            synchronized(this) {
                val now = clock()
                val recent = failures.getOrPut(provider) { mutableMapOf() }
                recent.values.removeIf { it < now - windowMillis }
                recent[station] = now
                (recent.size >= minStations && playing[provider] != false).also { if (it) playing[provider] = false }
            }
        if (out) report(provider, true)
    }

    /** A provider channel plays: there is no outage, or it ended. */
    fun ok(provider: String) {
        val back =
            synchronized(this) {
                failures.remove(provider)
                playing.put(provider, true) != true
            }
        if (back) report(provider, false)
    }

    private fun report(
        provider: String,
        out: Boolean,
    ) {
        runCatching {
            onChange(
                provider,
                out,
            )
        }.onFailure { log.warn("Could not save the state of provider {}: {}", provider, it.message) }
    }

    private companion object {
        const val MIN_STATIONS = 3
        const val WINDOW_MILLIS = 15 * 60_000L
    }
}
