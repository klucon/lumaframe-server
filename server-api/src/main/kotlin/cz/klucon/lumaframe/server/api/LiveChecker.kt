/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.extensions.external.AddonProviderFailure
import cz.klucon.lumaframe.server.extensions.live.LiveStations
import cz.klucon.lumaframe.server.extensions.live.LiveTvService
import cz.klucon.lumaframe.server.playback.LiveProbe
import cz.klucon.lumaframe.server.playback.LiveStreamManager
import cz.klucon.lumaframe.server.playback.LiveVideo
import cz.klucon.lumaframe.server.playback.ProbeResult
import cz.klucon.lumaframe.server.storage.LiveChannel
import cz.klucon.lumaframe.server.storage.LiveCheckStore
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors

/** The provider has no free connection for the check (viewers hold all of them). */
class LiveCheckBusyException : IllegalStateException("The provider has no free connection")

/**
 * Live TV source check: every night all sources in turn, from the admin a single channel. Gentle to the provider:
 * only one connection, a pause between sources, and a provider someone is watching is not checked (if watching
 * starts during a check, the check stops) – the account's concurrent connection limit belongs to viewers.
 */

class LiveChecker(
    private val service: LiveTvService,
    private val stations: LiveStations,
    private val streams: LiveStreamManager,
    private val store: LiveCheckStore,
) {
    private val log = LoggerFactory.getLogger(LiveChecker::class.java)
    private val executor =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lumaframe-live-check").apply { isDaemon = true } }

    /** Finishes manual checks interrupted by a restart; the nightly check is started by the task scheduler. */
    fun start() {
        if (streams.ffmpegPath == null) return
        runCatching { store.queued() }.getOrDefault(emptyList()).forEach { id -> executor.execute { runQueued(id) } }
    }

    /**
     * Queues a check of a channel's sources; returns the number of sources, null = the channel does not exist or FFmpeg is missing.
     * A manual check may run even during watching when the provider has a free connection; otherwise [LiveCheckBusyException].
     */
    fun checkStation(id: Long): Int? {
        val station =
            stations.all(service.addons().map { it.id }).firstOrNull { it.id == id }?.takeIf { streams.ffmpegPath != null } ?: return null
        if (station.sources.none { streams.freeConnections(it.addonId) > 0 }) throw LiveCheckBusyException()
        store.enqueue(id)
        executor.execute { runQueued(id) }
        return station.sources.size
    }

    /** Channels in the queue (waiting or running) – for the admin. */
    fun queued(): Set<Long> = runCatching { store.queued().toSet() }.getOrDefault(emptySet())

    private fun runQueued(id: Long) {
        runCatching {
            stations
                .all(service.addons().map { it.id })
                .firstOrNull { it.id == id }
                ?.sources
                ?.forEach { source -> checkAndWait(source, manual = true)?.let { save(source, it) } }
        }.onFailure { log.warn("Checking channel {} failed: {}", id, it.message) }
        runCatching { store.dequeue(id) }
    }

    /**
     * Checking all sources (a scheduled task, by default daily at 3:00); returns the number of sources. When nothing of an add-on
     * broadcasts, it ends with an error – the administrator sees it in Server status.
     */
    fun checkAll(onProgress: (Int, Int) -> Unit = { _, _ -> }): Int {
        if (streams.ffmpegPath == null) return 0
        val sources = stations.all(service.addons().map { it.id }).flatMap { it.sources }.filter { !it.missing }
        log.info("Checking live TV sources: {} sources", sources.size)
        val results = LiveCheckResults(::save)
        val retry = mutableListOf<LiveChannel>()
        sources.forEachIndexed { i, source ->
            onProgress(i, sources.size)
            checkAndWait(source, manual = false)?.let { if (it.status == OK) results.add(source, it) else retry += source }
        }
        // A short provider outage must not mark a channel off air for a whole day: a failed source is tried once more at the end.
        retry.forEach { source ->
            checkAndWait(source, manual = false)?.let { result ->
                if (result.status != OK) log.info("Live TV source {} ({}) failed twice: {}", source.name, source.id, result.status)
                results.add(source, result)
            }
        }
        val suspicious = results.finish()
        log.info("Live TV source check finished")
        check(suspicious.isEmpty()) {
            val names = service.addons().associate { it.id to it.name }
            suspicious.entries.joinToString("; ") { (id, count) ->
                "${names[id] ?: id}: none of $count sources broadcasts, probably an add-on error. The result was not saved."
            }
        }
        return sources.size
    }

    /**
     * Check and pause: the provider keeps a closed connection for a few more seconds – without a pause the next source would hit
     * the account's concurrent connection limit and come out falsely as not broadcasting.
     */
    private fun checkAndWait(
        source: LiveChannel,
        manual: Boolean,
    ): ProbeResult? = probe(source, manual).also { Thread.sleep(PAUSE_MS) }

    /** The nightly check only without viewers; a manual one even during watching, while a free connection remains. */
    private fun busy(
        addonId: String,
        manual: Boolean,
    ) = if (manual) streams.freeConnections(addonId) < 1 else streams.active().any { it.provider == addonId }

    /** Checks a source; null = not checked (provider busy, another add-on error). */
    private fun probe(
        source: LiveChannel,
        manual: Boolean,
    ): ProbeResult? {
        val ffmpeg = streams.ffmpegPath?.takeIf { !busy(source.addonId, manual) } ?: return null
        return try {
            val stream = service.stream(source)
            // The check stops as soon as viewers would have no connection left (nightly: as soon as someone starts watching).
            LiveProbe.run(ffmpeg, stream.url, stream.userAgent) { busy(source.addonId, manual) }
        } catch (e: AddonProviderFailure) {
            // The provider did not hand out the channel stream: not broadcasting. Another error (sign-in, add-on) is not recorded.
            if (e.code == "stream-unavailable") ProbeResult(LiveCheckResults.DEAD) else null
        }
    }

    private fun save(
        source: LiveChannel,
        result: ProbeResult,
    ) = store.save(source.id, result.status, result.codec, result.width, result.height)

    /** The source started playing for a viewer: it broadcasts, whatever the last check said. */
    fun playing(
        sourceId: Long,
        video: LiveVideo? = null,
    ) {
        runCatching { store.save(sourceId, "ok", video?.codec, video?.width, video?.height) }
            .onFailure { log.warn("Could not save the state of source {}: {}", sourceId, it.message) }
    }

    private companion object {
        const val PAUSE_MS = 8_000L
        const val OK = "ok"
    }
}
