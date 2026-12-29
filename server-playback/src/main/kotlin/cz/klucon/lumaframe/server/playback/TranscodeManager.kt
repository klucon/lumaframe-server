/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.playback

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** All transcode slots are taken. */
class TranscodeBusyException : IllegalStateException("The server is transcoding other videos, try again shortly")

/** One transcode for one viewer: FFmpeg writes segments into its own folder in /cache/transcode. */
class TranscodeSession internal constructor(
    val id: String,
    internal val owner: String,
    val options: TranscodeOptions,
    internal val dir: Path,
    /** Remux start in ms (for VOD transcoding always 0 – the player controls the position through segments). */
    val startMs: Long,
) {
    @Volatile internal var process: Process? = null

    /** The session has ended – no new FFmpeg is started for it. */
    @Volatile internal var closed = false

    @Volatile internal var startSegment = 0

    @Volatile internal var lastAccess = System.currentTimeMillis()

    /** Hardware acceleration; after a failed attempt the session switches to the CPU. */
    @Volatile internal var hardware = options.hardware

    /** Decoding on the GPU; after the GPU decoder crashes, the CPU decodes and the GPU keeps encoding. */
    @Volatile internal var hwDecode = options.hwDecode

    internal val effectiveOptions: TranscodeOptions get() = options.copy(hardware = hardware, hwDecode = hwDecode)

    /** Finished segments (also from earlier FFmpeg runs in this session). */
    internal val done: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    /** Transcoding with a complete segment list (seekable anywhere); remuxing uses the list from FFmpeg. */
    val vod: Boolean get() = !options.copyVideo
}

/**
 * Transcoding sessions (MEDIA-PIPELINE): 6 s HLS segments on demand. When the player wants a segment far
 * from where FFmpeg currently is, the transcode restarts from that segment. Idle sessions end after [idleMillis]
 * and their files are deleted; at most [maxSessions] concurrent transcodes.
 */
class TranscodeManager(
    private val ffmpeg: FfmpegFeatures?,
    cacheDir: Path,
    private val maxSessions: Int = DEFAULT_MAX_SESSIONS,
    private val idleMillis: Long = DEFAULT_IDLE_MILLIS,
) {
    private val log = LoggerFactory.getLogger(TranscodeManager::class.java)
    private val root: Path = cacheDir.resolve("transcode")
    private val sessions = ConcurrentHashMap<String, TranscodeSession>()
    private val reaper =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "lumaframe-transcode-reaper").apply { isDaemon = true }
        }
    private val random = SecureRandom()

    val available: Boolean get() = ffmpeg != null

    /** Detected FFmpeg capabilities (shared with downloads for the road). */
    val features: FfmpegFeatures? get() = ffmpeg

    /** GPU node when transcoding runs on it (VAAPI); null = CPU. */
    val hardwareDevice: String? get() = ffmpeg?.vaapiDevice

    /** Maximum concurrent transcodes and how many are running now (Dashboard, Transcoding page). */
    val limit: Int get() = maxSessions
    val active: Int get() = sessions.size

    fun start() {
        root.toFile().deleteRecursively() // leftovers of transcodes from the previous run (only our own folder in the cache)
        Files.createDirectories(root)
        // An exception in the cleanup must not stop the scheduled runs permanently.
        reaper.scheduleWithFixedDelay(
            { runCatching { reapIdle() }.onFailure { log.warn("Transcode cleanup failed: {}", it.toString()) } },
            REAP_SECONDS,
            REAP_SECONDS,
            TimeUnit.SECONDS,
        )
    }

    fun stopAll() {
        sessions.keys.toList().forEach { id -> sessions[id]?.let { close(it) } }
        reaper.shutdownNow()
    }

    /** A new transcode for [owner] (sign-in session hash); their previous transcodes are stopped. */
    fun open(
        owner: String,
        options: TranscodeOptions,
        startMs: Long = 0,
    ): TranscodeSession {
        val features = ffmpeg ?: error("FFmpeg is not available")
        // The limit check and storing the session at once – concurrent requests do not exceed the limit.
        val session =
            synchronized(opening) {
                sessions.values.filter { it.owner == owner }.forEach(::close)
                if (sessions.size >= maxSessions) throw TranscodeBusyException()
                val id = ByteArray(ID_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }
                val dir = Files.createDirectories(root.resolve(id))
                TranscodeSession(id, owner, options, dir, if (options.copyVideo) startMs else 0).also { sessions[id] = it }
            }
        if (!session.vod) synchronized(session) { launch(features, session, 0) }
        return session
    }

    private val opening = Any()

    fun get(
        id: String,
        owner: String,
    ): TranscodeSession? = sessions[id]?.takeIf { it.owner == owner }?.also { it.lastAccess = System.currentTimeMillis() }

    fun close(
        id: String,
        owner: String,
    ) {
        get(id, owner)?.let(::close)
    }

    /** The segment list: a complete VOD list for transcoding, the list from FFmpeg for remuxing (waits until it exists). */
    fun playlist(session: TranscodeSession): String? =
        if (session.vod) {
            HlsCommands.vodPlaylist(session.options.durationMs)
        } else {
            waitFor(PLAYLIST_WAIT_MILLIS) { Files.exists(session.dir.resolve(FFMPEG_PLAYLIST)) }
            runCatching { Files.readString(session.dir.resolve(FFMPEG_PLAYLIST)) }.getOrNull()
        }

    /** Segment [k]; starts or restarts the transcode as needed and waits until the segment is finished. */
    fun segment(
        session: TranscodeSession,
        k: Int,
    ): Path? {
        val valid = ffmpeg != null && (!session.vod || k in 0 until HlsCommands.segmentCount(session.options.durationMs))
        if (valid) ensureRunning(session, k)
        val ok =
            valid &&
                waitFor(SEGMENT_WAIT_MILLIS) {
                    refresh(session).let { k in session.done } ||
                        !session.vod &&
                        session.process?.isAlive != true
                }
        val retry = ok && synchronized(session) { recover(ffmpeg, session, k) }
        if (retry) return segment(session, k)
        return if (ok && k in session.done) session.dir.resolve("seg$k.ts") else null
    }

    /** VOD transcoding: when segment [k] is not finished and FFmpeg is elsewhere (stopped, ahead, far behind), restart from [k]. */
    private fun ensureRunning(
        session: TranscodeSession,
        k: Int,
    ) {
        val features = ffmpeg ?: return
        synchronized(session) {
            refresh(session)
            if (!session.vod || k in session.done) return
            recover(features, session, k)
            val running = session.process?.isAlive == true
            val ahead = session.done.filter { it >= session.startSegment }.maxOrNull() ?: (session.startSegment - 1)
            if (!running || k < session.startSegment || k > ahead + RESTART_DISTANCE) launch(features, session, k)
        }
    }

    /**
     * Fallback after a GPU transcode crash: first decode on the CPU and keep encoding on the GPU (the GPU decoder,
     * on a file with a damaged start, switches to plain frames and the GPU filter chain fails; segments from the failed
     * run are discarded and transcoded again); if that fails too, the whole transcode on the CPU. true = transcode restarted.
     */
    private fun recover(
        features: FfmpegFeatures,
        session: TranscodeSession,
        k: Int,
    ): Boolean {
        val p = session.process
        val failed =
            !session.closed && p != null && !p.isAlive && p.exitValue() != 0 && session.hardware && features.vaapiDevice != null
        val action =
            when {
                !failed -> null
                session.vod && session.hwDecode -> {
                    log.warn("Transcode {}: GPU decoding failed – decoding on the CPU", session.id)
                    session.hwDecode = false
                    session.done.removeIf { it >= session.startSegment }
                    session.startSegment
                }
                session.done.none { it >= session.startSegment } -> {
                    log.warn("Transcode {} on the GPU failed – retrying on the CPU", session.id)
                    session.hardware = false
                    k
                }
                else -> null
            }
        action?.let { launch(features, session, it) }
        return action != null
    }

    private fun launch(
        features: FfmpegFeatures,
        session: TranscodeSession,
        startSegment: Int,
    ) {
        if (session.closed) return
        session.process?.let { stopProcess(it) }
        Files.deleteIfExists(session.dir.resolve(FFMPEG_PLAYLIST))
        session.startSegment = startSegment
        val command =
            if (session.vod) {
                HlsCommands.transcode(features, session.effectiveOptions, session.dir, startSegment)
            } else {
                HlsCommands.transcode(features, session.effectiveOptions, session.dir, 0).let { cmd ->
                    // remux: start from the viewer's position (seek with -ss before the input, segments numbered from 0)
                    if (session.startMs > 0) {
                        cmd.take(LEADING_ARGS) + listOf("-ss", "%.3f".format(java.util.Locale.ROOT, session.startMs / MILLIS)) +
                            cmd.drop(LEADING_ARGS)
                    } else {
                        cmd
                    }
                }
            }
        log.debug("Transcode {} from segment {}: {}", session.id, startSegment, command.joinToString(" "))
        session.process =
            ProcessBuilder(command)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(session.dir.resolve("ffmpeg.log").toFile())
                .start()
    }

    /** Finished segments according to the list FFmpeg writes (a segment appears there only once complete). */
    private fun refresh(session: TranscodeSession) {
        val list = runCatching { Files.readAllLines(session.dir.resolve(FFMPEG_PLAYLIST)) }.getOrDefault(emptyList())
        list
            .mapNotNull {
                SEGMENT
                    .find(it)
                    ?.groupValues
                    ?.get(1)
                    ?.toIntOrNull()
            }.forEach { session.done += it }
    }

    private fun reapIdle() {
        val now = System.currentTimeMillis()
        sessions.values.filter { now - it.lastAccess > idleMillis }.forEach {
            log.debug("Transcode {} idle – stopped", it.id)
            close(it)
        }
    }

    private fun close(session: TranscodeSession) {
        // Under the session lock: a waiting segment() then does not take the stopped FFmpeg for a GPU crash and start a new one.
        synchronized(session) {
            session.closed = true
            sessions.remove(session.id)
            session.process?.let { stopProcess(it) }
        }
        session.dir.toFile().deleteRecursively() // only this session's folder in /cache/transcode
    }

    private fun stopProcess(p: Process) {
        p.destroy()
        if (!p.waitFor(STOP_SECONDS, TimeUnit.SECONDS)) p.destroyForcibly()
    }

    private fun waitFor(
        millis: Long,
        condition: () -> Boolean,
    ): Boolean {
        val deadline = System.currentTimeMillis() + millis
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) return false
            Thread.sleep(POLL_MILLIS)
        }
        return true
    }

    private companion object {
        const val DEFAULT_MAX_SESSIONS = 2
        const val DEFAULT_IDLE_MILLIS = 60_000L
        const val REAP_SECONDS = 10L
        const val ID_BYTES = 12
        const val RESTART_DISTANCE = 4
        const val SEGMENT_WAIT_MILLIS = 30_000L
        const val PLAYLIST_WAIT_MILLIS = 20_000L
        const val POLL_MILLIS = 100L
        const val STOP_SECONDS = 3L
        const val MILLIS = 1000.0
        const val LEADING_ARGS = 5 // ffmpeg -hide_banner -loglevel error -nostdin
        const val FFMPEG_PLAYLIST = "ffmpeg.m3u8"
        val SEGMENT = Regex("^seg(\\d+)\\.ts$")
    }
}
