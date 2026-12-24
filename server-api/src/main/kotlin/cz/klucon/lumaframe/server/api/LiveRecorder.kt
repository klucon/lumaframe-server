/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.extensions.external.AddonProviderFailure
import cz.klucon.lumaframe.server.extensions.live.LiveStations
import cz.klucon.lumaframe.server.extensions.live.LiveTvService
import cz.klucon.lumaframe.server.extensions.live.StationView
import cz.klucon.lumaframe.server.playback.LiveBusyException
import cz.klucon.lumaframe.server.playback.LiveStream
import cz.klucon.lumaframe.server.playback.LiveStreamManager
import cz.klucon.lumaframe.server.playback.RecordingFiles
import cz.klucon.lumaframe.server.playback.SegmentCollector
import cz.klucon.lumaframe.server.storage.LiveChannel
import cz.klucon.lumaframe.server.storage.Recording
import cz.klucon.lumaframe.server.storage.RecordingStatus
import cz.klucon.lumaframe.server.storage.RecordingStore
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The live TV recorder. It connects to the channel as another viewer and stores finished segments. On an outage it tries further sources
 * and continues with a new part; when done, the parts are joined into one file. A recording survives even a server restart.
 */
class LiveRecorder(
    private val service: LiveTvService,
    private val stations: LiveStations,
    private val streams: LiveStreamManager,
    val store: RecordingStore,
    val settings: RecordingSettings,
    ffprobe: String?,
) {
    private val log = LoggerFactory.getLogger(LiveRecorder::class.java)
    private val output = RecordingOutput(RecordingFiles(streams.ffmpegPath ?: "ffmpeg", ffprobe))
    private val active = ConcurrentHashMap.newKeySet<Long>()
    private val stopping = ConcurrentHashMap.newKeySet<Long>()
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lumaframe-recorder").apply { isDaemon = true } }
    private val workers = Executors.newCachedThreadPool { r -> Thread(r, "lumaframe-recording").apply { isDaemon = true } }

    /** A recording ended (saved, incomplete or failed). */
    @Volatile var onFinished: (Recording) -> Unit = {}

    val available: Boolean get() = streams.ffmpegPath != null

    fun start() {
        timer.scheduleWithFixedDelay({
            runCatching { tick() }.onFailure { log.warn("Recording check failed: {}", it.toString()) }
        }, START_SECONDS, TICK_SECONDS, TimeUnit.SECONDS)
    }

    /** Channel sources that may be recorded from (an add-on option). */
    fun sources(station: StationView): List<LiveChannel> = station.playback(null).sources.filter { service.recordingAllowed(it.addonId) }

    /** Starts what is due; recordings interrupted by a restart continue or are finished from what is stored. */
    internal fun tick(now: Instant = Instant.now()) {
        val options = settings.read()
        store.open().filter { it.id !in active && !now.isBefore(options.begin(it)) }.forEach { r ->
            val over = !now.isBefore(options.end(r))
            when {
                over && r.status == RecordingStatus.SCHEDULED -> fail(r, "missed")
                options.folder == null -> fail(r, "no-folder")
                active.add(r.id) ->
                    workers.execute {
                        // An unexpected error: the recording ends with an error, not with a restart every few seconds.
                        runCatching { work(r, options.folder) }.onFailure { e ->
                            log.warn("Recording {} failed: {}", r.id, e.toString())
                            if (store.get(r.id) != null) runCatching { fail(r, "save-failed") }
                        }
                    }
            }
        }
    }

    /** Ends a running recording early; the recorded part is saved. */
    fun stop(id: Long) {
        stopping.add(id)
    }

    /** Deletes the record, the partial data and with [file] also the saved file. */
    fun delete(
        r: Recording,
        file: Boolean,
    ) {
        // A running recording stops and saves nothing more – no orphaned file may appear after deletion.
        deleted.add(r.id)
        stopping.add(r.id)
        settings.read().folder?.let { output.clean(output.work(it, r.id)) }
        if (file) r.path?.let { output.delete(Path.of(it)) }
        store.delete(r.id)
        if (r.id !in active) deleted.remove(r.id)
    }

    private val deleted =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet<Long>()

    private fun work(
        r: Recording,
        folder: Path,
    ) {
        try {
            store.setStatus(r.id, RecordingStatus.RECORDING)
            log.info("Recording {} starting: {}", r.id, r.stationName)
            var full = false
            while (!over(r.id) && !full) {
                full = !settings.read().hasSpace()
                if (!full && !capture(r, folder)) Thread.sleep(RETRY_MILLIS)
            }
            val current = store.get(r.id)
            if (r.id in deleted || current == null) output.clean(output.work(folder, r.id)) else finish(current, folder, full)
        } catch (e: IOException) {
            log.warn("Recording {} failed: {}", r.id, e.toString())
            fail(r, "save-failed")
        } finally {
            stopping.remove(r.id)
            deleted.remove(r.id)
            active.remove(r.id)
        }
    }

    /** The end of the programme with padding (the time may change during recording), or a stop request. */
    private fun over(id: Long): Boolean {
        val r = store.get(id)
        return id in stopping || r == null || !Instant.now().isBefore(settings.read().end(r))
    }

    /** One round over the channel's sources; false = nothing could be recorded now (provider busy or not broadcasting). */
    private fun capture(
        r: Recording,
        folder: Path,
    ): Boolean {
        val station = stations.all(service.addons().map { it.id }).firstOrNull { it.id == r.stationId } ?: return false
        return sources(station).any { source -> !over(r.id) && record(r, source, folder) }
    }

    private fun record(
        r: Recording,
        source: LiveChannel,
        folder: Path,
    ): Boolean {
        val owner = LiveStream.RECORDER + r.id
        val stream = open(r.id, owner, source) ?: return false
        return try {
            collect(r.id, stream, owner, output.nextPart(output.work(folder, r.id)))
        } finally {
            streams.close(stream.id, owner)
        }
    }

    /** Connects the recording to the channel; null = the provider is busy or did not hand out the stream. */
    private fun open(
        id: Long,
        owner: String,
        source: LiveChannel,
    ): LiveStream? =
        try {
            val s = service.stream(source)
            streams.open(owner, "${source.addonId}:${source.channelId}", source.addonId, s.url, s.maxConnections, userAgent = s.userAgent)
        } catch (_: LiveBusyException) {
            null
        } catch (e: AddonProviderFailure) {
            log.info("Recording {}: source not available ({})", id, e.code)
            null
        }

    /** Stores segments until the programme ends or the stream goes silent; false = nothing arrived. */
    private fun collect(
        id: Long,
        stream: LiveStream,
        owner: String,
        part: Path,
    ): Boolean {
        val collector = SegmentCollector(stream)
        var total = 0
        Files.newOutputStream(part).use { out ->
            var last = System.nanoTime()
            var checked = last
            var run = true
            while (run) {
                val count = collector.collect(out)
                val now = System.nanoTime()
                if (count > 0) last = now
                total += count
                if (seconds(checked, now) >= CHECK_SECONDS) {
                    checked = now
                    run = !over(id) && settings.read().hasSpace()
                }
                run = run && id !in stopping && streams.get(stream.id, owner) != null && seconds(last, now) < STALL_SECONDS
                if (run) Thread.sleep(POLL_MILLIS)
            }
        }
        if (total == 0) Files.deleteIfExists(part)
        return total > 0
    }

    private fun finish(
        r: Recording,
        folder: Path,
        full: Boolean,
    ) {
        val options = settings.read()
        val early = r.id in stopping
        if (output.parts(output.work(folder, r.id)).isEmpty()) {
            output.clean(output.work(folder, r.id))
            return if (early) {
                store.setStatus(r.id, RecordingStatus.CANCELLED).let { }
            } else {
                fail(r, if (full) "disk-full" else "no-signal")
            }
        }
        val (file, seconds) = output.save(r, folder, options.before) ?: return fail(r, "save-failed")
        // What could have been recorded: from the start with padding, for a running programme from the request.
        val from = maxOf(options.begin(r), r.createdAt)
        val expected = Duration.between(from, options.end(r)).seconds
        val tolerance = (expected / TOLERANCE_PART).coerceIn(MIN_TOLERANCE_SECONDS, TOLERANCE_SECONDS)
        val complete = !full && (early || seconds == null || seconds >= expected - tolerance)
        store.saved(r.id, file.toString(), Files.size(file), complete)
        log.info("Recording {} saved, {}", r.id, if (complete) "complete" else "incomplete")
        report(r.id)
        keepNewest(r.ruleId)
    }

    /** A rule with a limited count: older recordings are deleted including files; without a limit everything stays. */
    private fun keepNewest(ruleId: Long?) {
        val keep = store.rules().firstOrNull { it.id == ruleId }?.keep ?: return
        store.saved(ruleId!!).drop(keep).forEach { delete(it, file = true) }
    }

    private fun fail(
        r: Recording,
        error: String,
    ) {
        log.warn("Recording {} did not succeed: {}", r.id, error)
        store.setStatus(r.id, RecordingStatus.FAILED, error)
        report(r.id)
    }

    private fun report(id: Long) {
        runCatching { store.get(id)?.let(onFinished) }.onFailure { log.warn("Notification for recording {} failed: {}", id, it.toString()) }
    }

    private companion object {
        const val START_SECONDS = 15L
        const val TICK_SECONDS = 10L
        const val POLL_MILLIS = 1_000L
        const val RETRY_MILLIS = 15_000L
        const val CHECK_SECONDS = 10L
        const val STALL_SECONDS = 45L
        const val MIN_TOLERANCE_SECONDS = 15L
        const val TOLERANCE_SECONDS = 120L
        const val TOLERANCE_PART = 10L
    }
}

private fun seconds(
    from: Long,
    to: Long,
) = TimeUnit.NANOSECONDS.toSeconds(to - from)
