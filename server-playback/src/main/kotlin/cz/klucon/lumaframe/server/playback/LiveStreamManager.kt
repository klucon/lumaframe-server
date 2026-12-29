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
import java.util.concurrent.atomic.AtomicReference

/** The provider account has no free connection (limit of concurrent streams). */
class LiveBusyException : IllegalStateException("All connections to the live TV provider are in use")

/**
 * The live stream of one channel: FFmpeg reads the provider's stream and writes a sliding HLS window. It is shared by
 * all viewers of the channel (this saves account connections, for example 3 concurrent ones).
 */
class LiveStream internal constructor(
    val id: String,
    /** Channel key (`addon:channel`). */
    val key: String,
    /** Provider (add-on) – the connection limit is counted for it. */
    val provider: String,
    internal val dir: Path,
) {
    @Volatile internal var process: Process? = null

    /** Input tracks (audio, subtitles) from the FFmpeg output; null = not detected yet. */
    @Volatile var tracks: LiveTracks? = null
        internal set

    /** The selected audio track (order among the input's audio tracks). */
    var audio: Int = 0
        internal set

    /** The selected subtitles (order among the input's subtitle tracks); null = no subtitles. */
    var subtitle: Int? = null
        internal set

    /** Codecs for the HLS master playlist (detected from the first segment); null = not detected yet. */
    @Volatile internal var codecs: String? = null

    internal val viewers = ConcurrentHashMap<String, Long>()

    /** Viewers who want to pause and seek (time shift); older segments are kept only for them. */
    internal val shifters: MutableSet<String> = ConcurrentHashMap.newKeySet()

    val shifted: Boolean get() = shifters.isNotEmpty()

    /** The oldest segment the server still offers. */
    @Volatile internal var firstSegment = 0

    /** The viewer [owner] will (or will not) pause and seek the stream. */
    fun allowShift(
        owner: String,
        on: Boolean,
    ) {
        if (on) shifters.add(owner) else shifters.remove(owner)
    }

    /** Subtitle list for the same segments as the video list. */
    fun subtitles(owner: String): String? =
        runCatching { Files.readString(dir.resolve(LiveCommands.SUBTITLE_PLAYLIST)) }.getOrNull()?.let { visible(owner, it) }

    /** Only a viewer with time shift gets the long list, the others a short sliding window. */
    internal fun visible(
        owner: String?,
        text: String,
    ): String {
        val last = LivePlaylist.segments(text).lastOrNull()?.first ?: return text
        val long = owner != null && owner in shifters
        return LivePlaylist.from(text, if (long) firstSegment else last - LiveCommands.WINDOW + 1)
    }

    internal val startedAt = System.currentTimeMillis()

    /** A source to be recorded as streaming once it starts. */
    private val unconfirmed = AtomicReference<Long?>()

    /** At the last check the source was streaming: if it does not start now, it may be a provider outage. */
    @Volatile var expected = false
        private set

    fun confirmWhenPlaying(
        sourceId: Long,
        expected: Boolean = false,
    ) {
        unconfirmed.set(sourceId)
        this.expected = expected
    }

    /** The source to confirm; returned only once. */
    fun takeUnconfirmed(): Long? = unconfirmed.getAndSet(null)

    /** Viewers without recordings. */
    val viewerCount: Int get() = viewers.keys.count { !it.startsWith(RECORDER) }

    /** The server (also) records the stream. */
    val recorded: Boolean get() = viewers.keys.any { it.startsWith(RECORDER) }

    val alive: Boolean get() = process?.isAlive == true

    companion object {
        /** Prefix of the name of a viewer that is a recording. */
        const val RECORDER = "recording:"
    }
}

/**
 * Live stream management: at most one [LiveStream] per channel, a viewer is detached after [idleMillis] without a request and a
 * stream without viewers is stopped (FFmpeg ends, the files are deleted). The provider's stream URL contains
 * credentials – it is never logged or returned to the client.
 */
class LiveStreamManager(
    private val ffmpeg: FfmpegFeatures?,
    cacheDir: Path,
    private val idleMillis: Long = DEFAULT_IDLE_MILLIS,
    private val startMillis: Long = DEFAULT_START_MILLIS,
    private val shift: LiveShift = LiveShift(),
) {
    private val log = LoggerFactory.getLogger(LiveStreamManager::class.java)
    private val root: Path = cacheDir.resolve("live")
    private val streams = ConcurrentHashMap<String, LiveStream>()
    private val random = SecureRandom()
    private val reaper =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "lumaframe-live-reaper").apply { isDaemon = true }
        }

    val available: Boolean get() = ffmpeg != null

    /** The last known limit of concurrent provider connections (from the add-on's response). */
    private val limits = ConcurrentHashMap<String, Int>()

    /**
     * Free provider connections for source checks: the limit minus running streams; when the limit is unknown,
     * a connection is free only when nothing is being watched.
     */
    fun freeConnections(provider: String): Int {
        val used = streams.values.count { it.provider == provider && it.alive }
        return limits[provider]?.let { it - used } ?: if (used == 0) 1 else 0
    }

    /** FFmpeg for source checks; null = missing. */
    val ffmpegPath: String? get() = ffmpeg?.path

    /** GPU node for HEVC transcoding (VAAPI); null = CPU transcoding. The server sets it from the browser transcoding. */
    @Volatile var vaapiDevice: String? = null

    /** Running streams (Dashboard). */
    fun active(): List<LiveStream> = streams.values.filter { it.alive }

    fun start() {
        root.toFile().deleteRecursively() // leftovers from the previous run (only our own folder in the cache)
        Files.createDirectories(root)
        // An exception in the cleanup must not stop the scheduled runs permanently.
        reaper.scheduleWithFixedDelay(
            { runCatching { reap() }.onFailure { log.warn("Live stream cleanup failed: {}", it.toString()) } },
            REAP_SECONDS,
            REAP_SECONDS,
            TimeUnit.SECONDS,
        )
    }

    fun stopAll() {
        streams.values.toList().forEach(::stop)
        reaper.shutdownNow()
    }

    /**
     * The viewer [owner] wants channel [key]: they join the running stream, otherwise a new one starts (when the provider has
     * a free connection). The viewer's previous channel is detached.
     */
    @Synchronized
    fun open(
        owner: String,
        key: String,
        provider: String,
        url: String,
        maxConnections: Int?,
        transcode: Transcode? = null,
        userAgent: String? = null,
        audio: Int = 0,
        subtitle: Int? = null,
    ): LiveStream {
        val features = ffmpeg ?: error("FFmpeg is not available")
        // Another track = its own stream: shared by viewers with the same choice, the previous one is detached from the viewer.
        val known = streams.values.firstOrNull { it.key.substringBefore(LiveTracks.SEPARATOR) == key }?.tracks ?: tracks[key]
        val teletext = subtitle != null && known?.subtitles?.getOrNull(subtitle)?.codec == "dvb_teletext"
        val streamKey = key + LiveTracks.keySuffix(audio, subtitle)
        streams.values.filter { it.key != streamKey }.forEach { leave(it, owner) }
        streams.values.firstOrNull { it.key == streamKey && it.alive }?.let { running ->
            running.viewers[owner] = now()
            return running
        }
        streams.values.filter { it.key == streamKey }.forEach(::stop)
        val used = streams.values.count { it.provider == provider && it.alive }
        maxConnections?.let { limits[provider] = it }
        if (maxConnections != null && used >= maxConnections) throw LiveBusyException()
        val id = ByteArray(ID_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val stream = LiveStream(id, streamKey, provider, Files.createDirectories(root.resolve(id)))
        stream.audio = audio
        stream.subtitle = subtitle
        stream.viewers[owner] = now()
        val video = transcode?.let { Video.of(vaapiDevice, it.maxWidth) } ?: Video.Copy
        val process =
            ProcessBuilder(
                LiveCommands.hls(features.path, url, stream.dir, video, userAgent, LiveCommands.Tracks(audio, subtitle, teletext)),
            ).redirectErrorStream(true)
                .start()
        stream.process = process
        readTracks(process, stream) { tracks[key] = it }
        streams[id] = stream
        log.info("Live stream {} started ({} viewers, provider {})", id, stream.viewerCount, provider)
        return stream
    }

    /** The last detected tracks of the channel (key without the track choice) – for teletext subtitles at the next choice. */
    private val tracks = ConcurrentHashMap<String, LiveTracks>()

    /** The stream belonging to the viewer [owner]; refreshes their presence. */
    fun get(
        id: String,
        owner: String,
    ): LiveStream? =
        streams[id]?.let { stream ->
            val keys = stream.viewersOf(owner)
            if (keys.isEmpty()) return null
            keys.forEach { stream.viewers[it] = now() }
            stream
        }

    /** The HLS segment list for the viewer; waits for the first segments after start. Null = the stream did not start. */
    fun playlist(
        stream: LiveStream,
        owner: String? = null,
    ): String? {
        val file = stream.dir.resolve(LiveCommands.PLAYLIST)
        val deadline = now() + startMillis
        while (now() < deadline && stream.alive && !ready(file)) Thread.sleep(POLL_MILLIS)
        return runCatching { Files.readString(file) }.getOrNull()?.takeIf { it.contains(".ts") }?.let { stream.visible(owner, it) }
    }

    private fun ready(file: Path) =
        Files.exists(file) && Files.readAllLines(file).count { it.endsWith(".ts") } >= LiveCommands.READY_SEGMENTS

    /** An HLS segment by name (only segments of this stream). */
    fun segment(
        stream: LiveStream,
        name: String,
    ): Path? =
        name
            .takeIf {
                LiveCommands.SEGMENT.matches(it) || LiveCommands.SUBTITLE_SEGMENT.matches(it)
            }?.let { stream.dir.resolve(it) }
            ?.takeIf { Files.isRegularFile(it) }

    /** The viewer went elsewhere (for example to a channel over DASH): detached from all streams. */
    @Synchronized
    fun leaveAll(owner: String) {
        streams.values.toList().forEach { leave(it, owner) }
    }

    /** The viewer left (closed the player). */
    @Synchronized
    fun close(
        id: String,
        owner: String,
    ) {
        streams[id]?.let { stream -> stream.viewersOf(owner).forEach { leave(stream, it) } }
    }

    private fun leave(
        stream: LiveStream,
        owner: String,
    ) {
        stream.viewers.remove(owner)
        stream.shifters.remove(owner)
        if (stream.viewers.isEmpty()) stop(stream)
    }

    @Synchronized
    internal fun reap() {
        val limit = now() - idleMillis
        streams.values.toList().forEach { stream ->
            stream.viewers.entries.removeIf { it.value < limit }
            stream.shifters.retainAll(stream.viewers.keys)
            if (stream.viewers.isEmpty() || !stream.alive) stop(stream)
        }
        shift.prune(streams.values.toList())
    }

    private fun stop(stream: LiveStream) {
        streams.remove(stream.id)
        stream.process?.let { p ->
            p.destroy()
            if (!p.waitFor(STOP_SECONDS, TimeUnit.SECONDS)) p.destroyForcibly()
        }
        stream.dir.toFile().deleteRecursively()
        log.info("Live stream {} stopped", stream.id)
    }

    private fun now() = System.currentTimeMillis()

    private companion object {
        const val DEFAULT_IDLE_MILLIS = 40_000L
        const val DEFAULT_START_MILLIS = 15_000L
        const val POLL_MILLIS = 200L
        const val REAP_SECONDS = 5L
        const val STOP_SECONDS = 3L
        const val ID_BYTES = 12
    }
}

/** FFmpeg output: input tracks from the input header, the rest is discarded (a full output must not block the process). */
private fun readTracks(
    process: Process,
    stream: LiveStream,
    found: (LiveTracks) -> Unit,
) {
    Thread({
        runCatching {
            process.inputStream.bufferedReader().use { reader ->
                val parser = LiveTracks.Parser()
                reader.lineSequence().forEach { line ->
                    if (stream.tracks == null && parser.accept(line.take(MAX_LOG_LINE))) {
                        parser.result().let {
                            stream.tracks = it
                            found(it)
                        }
                    }
                }
            }
        }
    }, "lumaframe-live-log").apply { isDaemon = true }.start()
}

private const val MAX_LOG_LINE = 2_000

/** FFmpeg command for a live stream: video is copied, audio to AAC stereo, sliding HLS window. */
object LiveCommands {
    /** `-user_agent` when the provider requires it (the CDN refuses FFmpeg's default). */
    fun userAgent(value: String?): List<String> = value?.let { listOf("-user_agent", it) }.orEmpty()

    const val PLAYLIST = "index.m3u8"
    val SEGMENT = Regex("^live[0-9]{1,9}\\.ts$")
    private const val SEGMENT_SECONDS = "2"

    /** How many segments a viewer without time shift gets. */
    const val WINDOW = 12

    /** The most segments in the FFmpeg list: an hour of two-second segments. [LiveShift] deletes older unneeded ones. */
    private const val KEPT = LiveShift.MAX_SECONDS / 2

    /** Seconds of input read right after start (five segments of player buffer + a reserve), then at real-time pace. */
    private const val INITIAL_BURST = "14"

    /** How many segments must be finished before the list is handed to the player (fast and smooth start). */
    const val READY_SEGMENTS = 2

    /** Track choice: audio by order, subtitles converted to WebVTT (null = no subtitles). */
    data class Tracks(
        val audio: Int = 0,
        val subtitle: Int? = null,
        /** Teletext subtitles: the decoder must output text, not an image. */
        val teletext: Boolean = false,
    )

    /** FFmpeg writes subtitles next to the master playlist (`index_vtt.m3u8`, segments `indexN.vtt`). */
    const val SUBTITLE_PLAYLIST = "index_vtt.m3u8"
    val SUBTITLE_SEGMENT = Regex("^index[0-9]{1,9}\\.vtt$")

    fun hls(
        ffmpeg: String,
        url: String,
        dir: Path,
        video: Video = Video.Copy,
        userAgent: String? = null,
        tracks: Tracks = Tracks(),
    ): List<String> =
        listOf(
            ffmpeg,
            "-hide_banner",
            "-nostdin",
            "-nostats",
            // info: the input header with tracks (audio, subtitles) for the choice in the player
            "-loglevel",
            "info",
            "-reconnect",
            "1",
            "-reconnect_streamed",
            "1",
            "-reconnect_on_network_error",
            "1",
            "-reconnect_delay_max",
            "5",
            "-rw_timeout",
            "15000000",
            "-fflags",
            "+genpts+discardcorrupt",
            // An IPTV provider sends ~60 s of buffered stream at once after connecting. Without pacing, FFmpeg produced segments
            // 1.8× faster than real time, the HLS window ran away and the player fell out of it (slow start, stutter).
            // The input is read at real-time pace, only the first few seconds at once for a fast start.
            "-readrate",
            "1",
            "-readrate_initial_burst",
            INITIAL_BURST,
        ) + userAgent(userAgent) + video.input + teletext(tracks) +
            listOf("-i", url, "-map", "0:v:0?", "-map", "0:a:${tracks.audio}?") + subtitleMap(tracks) + video.output +
            listOf(
                "-c:a",
                "aac",
                "-ac",
                "2",
                "-b:a",
                "160k",
                "-dn",
                "-f",
                "hls",
                "-hls_time",
                SEGMENT_SECONDS,
                "-hls_list_size",
                "$KEPT",
                "-hls_flags",
                "delete_segments+independent_segments+temp_file",
                "-hls_segment_filename",
                dir.resolve("live%d.ts").toString(),
                dir.resolve(PLAYLIST).toString(),
            )
}

private fun teletext(tracks: LiveCommands.Tracks) =
    if (tracks.teletext) listOf("-txt_format", "text", "-txt_page", "subtitle") else emptyList()

private fun subtitleMap(tracks: LiveCommands.Tracks) = tracks.subtitle?.let { listOf("-map", "0:s:$it", "-c:s", "webvtt") } ?: listOf("-sn")

/** Video transcoding at the player's request; [maxWidth] = the selected quality, null = source size. */
data class Transcode(
    val maxWidth: Int? = null,
)

/** Live stream video: an unchanged copy, or transcoding to H.264 when the client cannot play the picture directly. */
sealed class Video(
    val input: List<String>,
    val output: List<String>,
) {
    data object Copy : Video(emptyList(), listOf("-c:v", "copy"))

    /** GPU transcoding (VAAPI): decoding and encoding on the GPU, a keyframe every 2 s (HLS segments). */
    class Vaapi(
        device: String,
        width: Int? = null,
    ) : Video(
            listOf("-hwaccel", "vaapi", "-hwaccel_device", device, "-hwaccel_output_format", "vaapi"),
            (width?.let { listOf("-vf", "scale_vaapi=w=min($it\\,iw):h=-2:format=nv12") }.orEmpty()) +
                listOf("-c:v", "h264_vaapi") + bitrate(width) + listOf("-force_key_frames", KEY_FRAMES),
        )

    /** CPU transcoding when no GPU is available. */
    class Cpu(
        width: Int? = null,
    ) : Video(
            emptyList(),
            (width?.let { listOf("-vf", "scale=w=min($it\\,iw):h=-2") }.orEmpty()) +
                listOf("-c:v", "libx264", "-preset", "veryfast", "-crf", "23", "-pix_fmt", "yuv420p", "-force_key_frames", KEY_FRAMES),
        )

    companion object {
        private const val KEY_FRAMES = "expr:gte(t,n_forced*2)"
        private const val HD = 1280
        private const val SD = 854

        /** Video transcoding; [width] = at most this width (the viewer's quality choice), null = source size. */
        fun of(
            vaapi: String?,
            width: Int? = null,
        ): Video = vaapi?.let { Vaapi(it, width) } ?: Cpu(width)

        private fun bitrate(width: Int?): List<String> {
            val (rate, max, buffer) =
                when {
                    width == null || width > HD -> Triple("6M", "8M", "12M")
                    width > SD -> Triple("3M", "4M", "6M")
                    else -> Triple("1200k", "1800k", "2400k")
                }
            return listOf("-b:v", rate, "-maxrate", max, "-bufsize", buffer)
        }
    }
}

private const val VIEW = "#view"

/** The viewer's keys in the stream: their own and their MultiView windows ([viewOwner]). */
private fun LiveStream.viewersOf(owner: String) = viewers.keys.filter { it == owner || it.startsWith(owner + VIEW) }

/**
 * The viewer of one MultiView window: every window has its own stream, so opening a channel in one window does not stop the
 * others. Window 0 is the viewer themselves (it replaces the channel of the full-screen player).
 */
fun viewOwner(
    owner: String,
    view: Int,
): String = if (view <= 0) owner else owner + VIEW + view
