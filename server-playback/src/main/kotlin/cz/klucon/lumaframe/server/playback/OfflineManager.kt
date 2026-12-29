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

/** Quality of a download for the road: the largest width and the target video bitrate. */
enum class OfflineQuality(
    val key: String,
    val maxWidth: Int,
    val videoKbps: Int,
) {
    SD("sd", SD_WIDTH, SD_KBPS),
    HD("hd", HD_WIDTH, HD_KBPS),
    ;

    companion object {
        fun of(key: String?): OfflineQuality? = entries.firstOrNull { it.key == key }
    }
}

private const val SD_WIDTH = 854
private const val HD_WIDTH = 1280
private const val SD_KBPS = 1500
private const val HD_KBPS = 3000

/** State of one download. */
enum class OfflineState(
    val key: String,
) {
    QUEUED("queued"),
    RUNNING("running"),
    READY("ready"),
    FAILED("failed"),
}

/** What to convert: the source, its length, the chosen audio track and whether HDR needs tone mapping. */
data class OfflineSource(
    val input: Path,
    val durationMs: Long,
    val audioTrack: Int? = null,
    val toneMap: Boolean = false,
)

/** One download: a file converted into a single MP4 in /cache/offline/{id}. */
class OfflineJob internal constructor(
    val id: String,
    val owner: String,
    val fileId: Long,
    val quality: OfflineQuality,
    internal val source: OfflineSource,
    internal val dir: Path,
    val createdAt: Long,
) {
    @Volatile var state: OfflineState = OfflineState.QUEUED
        internal set

    /** Converted part of the title in ms (for the progress bar). */
    @Volatile var doneMs: Long = 0
        internal set

    @Volatile var readyAt: Long? = null
        internal set

    @Volatile internal var process: Process? = null

    @Volatile internal var cancelled = false

    /** Queued until the maintenance window opens. */
    @Volatile var waitingForWindow = false
        internal set

    val progress: Int get() =
        if (state ==
            OfflineState.READY
        ) {
            PERCENT
        } else {
            (doneMs * PERCENT / source.durationMs.coerceAtLeast(1)).toInt().coerceIn(0, PERCENT - 1)
        }

    val durationMs: Long get() = source.durationMs

    val output: Path get() = dir.resolve(OUTPUT)

    /** Size of the finished file; null while it is not ready. */
    val sizeBytes: Long? get() = if (state == OfflineState.READY) runCatching { Files.size(output) }.getOrNull() else null

    internal companion object {
        const val OUTPUT = "video.mp4"
        const val PERCENT = 100
    }
}

/** The account has too many downloads. */
class OfflineLimitException : IllegalStateException("Too many downloads – delete some first")

/**
 * Downloads for the road: converts a title into one smaller MP4 (H.264 + AAC stereo, faststart) that a phone
 * plays without a network. Only one conversion runs at a time (the others wait in a queue), so playback transcoding keeps
 * its capacity. Finished files are deleted after [keepMillis]; jobs live only in memory and the folder is cleared at start.
 */
class OfflineManager(
    private val ffmpeg: FfmpegFeatures?,
    cacheDir: Path,
    private val keepMillis: Long = DEFAULT_KEEP_MILLIS,
    private val perOwner: Int = DEFAULT_PER_OWNER,
    /** The maintenance window: false = queued conversions wait until it opens. */
    private val allowed: () -> Boolean = { true },
    private val waitMillis: Long = WAIT_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = LoggerFactory.getLogger(OfflineManager::class.java)
    private val root: Path = cacheDir.resolve("offline")
    private val jobs = ConcurrentHashMap<String, OfflineJob>()
    private val worker =
        Executors.newSingleThreadExecutor { r -> Thread(r, "lumaframe-offline").apply { isDaemon = true } }
    private val reaper =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lumaframe-offline-reaper").apply { isDaemon = true } }
    private val random = SecureRandom()

    val available: Boolean get() = ffmpeg != null

    fun start() {
        root.toFile().deleteRecursively() // leftovers from the previous run (only our own folder in the cache)
        Files.createDirectories(root)
        reaper.scheduleWithFixedDelay(
            { runCatching { reap() }.onFailure { log.warn("Offline cleanup failed: {}", it.toString()) } },
            REAP_MINUTES,
            REAP_MINUTES,
            TimeUnit.MINUTES,
        )
    }

    fun stopAll() {
        jobs.values.toList().forEach(::remove)
        worker.shutdownNow()
        reaper.shutdownNow()
    }

    /** Queues a conversion for [owner]; the same file in the same quality is not converted twice. */
    fun add(
        owner: String,
        fileId: Long,
        quality: OfflineQuality,
        source: OfflineSource,
    ): OfflineJob {
        val features = ffmpeg ?: error("FFmpeg is not available")
        val job =
            synchronized(jobs) {
                list(
                    owner,
                ).firstOrNull { it.fileId == fileId && it.quality == quality && it.state != OfflineState.FAILED }?.let { return it }
                if (list(owner).size >= perOwner) throw OfflineLimitException()
                val id = ByteArray(ID_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }
                OfflineJob(id, owner, fileId, quality, source, Files.createDirectories(root.resolve(id)), clock()).also { jobs[id] = it }
            }
        worker.execute { convert(features, job) }
        return job
    }

    fun list(owner: String): List<OfflineJob> = jobs.values.filter { it.owner == owner }.sortedBy { it.createdAt }

    fun get(
        id: String,
        owner: String,
    ): OfflineJob? = jobs[id]?.takeIf { it.owner == owner }

    fun delete(
        id: String,
        owner: String,
    ): Boolean = get(id, owner)?.also(::remove) != null

    private fun convert(
        features: FfmpegFeatures,
        job: OfflineJob,
    ) {
        // Outside the maintenance window the job stays queued (one worker: the queue keeps its order).
        while (!job.cancelled && !runCatching { allowed() }.getOrDefault(true)) {
            job.waitingForWindow = true
            Thread.sleep(waitMillis)
        }
        job.waitingForWindow = false
        if (job.cancelled) return
        job.state = OfflineState.RUNNING
        val hardware = features.vaapiDevice != null
        var ok = run(OfflineCommands.mp4(features, job.source, job.quality, job.output, hardware), job)
        // The GPU cannot handle some files – convert them once more on the CPU.
        if (!ok && hardware && !job.cancelled) ok = run(OfflineCommands.mp4(features, job.source, job.quality, job.output, false), job)
        if (job.cancelled) return
        job.state = if (ok) OfflineState.READY else OfflineState.FAILED
        if (ok) job.readyAt = clock() else log.warn("Offline conversion {} failed, see {}", job.id, job.dir.resolve(LOG))
    }

    private fun run(
        command: List<String>,
        job: OfflineJob,
    ): Boolean {
        job.doneMs = 0
        Files.deleteIfExists(job.output)
        val process =
            ProcessBuilder(command)
                .redirectError(job.dir.resolve(LOG).toFile())
                .start()
        job.process = process
        process.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line -> OfflineCommands.progressMs(line)?.let { job.doneMs = it } }
        }
        return process.waitFor() == 0 && Files.exists(job.output)
    }

    private fun remove(job: OfflineJob) {
        job.cancelled = true
        jobs.remove(job.id)
        job.process?.let { p ->
            p.destroy()
            if (!p.waitFor(STOP_SECONDS, TimeUnit.SECONDS)) p.destroyForcibly()
        }
        job.dir.toFile().deleteRecursively() // only this job's folder in /cache/offline
    }

    /** Deletes finished and failed downloads older than [keepMillis]. */
    internal fun reap() {
        val now = clock()
        jobs.values
            .filter {
                (it.readyAt ?: it.createdAt.takeIf { _ -> it.state == OfflineState.FAILED })?.let { t -> now - t > keepMillis } ==
                    true
            }.forEach(::remove)
    }

    private companion object {
        const val DEFAULT_KEEP_MILLIS = 3L * 24 * 60 * 60 * 1000
        const val DEFAULT_PER_OWNER = 10
        const val REAP_MINUTES = 30L
        const val ID_BYTES = 12
        const val STOP_SECONDS = 3L
        const val LOG = "ffmpeg.log"
        const val WAIT_MILLIS = 60_000L
    }
}

/** FFmpeg command for a download and reading its progress. */
object OfflineCommands {
    /** One MP4 with the moov atom at the start (faststart) – the phone can play it while it is still being saved. */
    fun mp4(
        ffmpeg: FfmpegFeatures,
        source: OfflineSource,
        quality: OfflineQuality,
        output: Path,
        hardware: Boolean,
    ): List<String> {
        val vaapi = ffmpeg.vaapiDevice?.takeIf { hardware }
        val options =
            TranscodeOptions(source.input, source.durationMs, source.audioTrack, maxWidth = quality.maxWidth, toneMap = source.toneMap)
        val video =
            if (vaapi != null) {
                listOf("-vf", HlsCommands.vaapiFilter(options, false), "-c:v", "h264_vaapi", "-rc_mode", "VBR")
            } else {
                listOf(
                    "-vf",
                    HlsCommands.videoFilter(ffmpeg, options),
                    "-c:v",
                    "libx264",
                    "-preset",
                    "veryfast",
                    "-profile:v",
                    "high",
                    "-pix_fmt",
                    "yuv420p",
                )
            }
        return listOf(ffmpeg.path, "-hide_banner", "-loglevel", "error", "-nostdin", "-nostats", "-progress", "pipe:1") +
            (if (vaapi != null) listOf("-init_hw_device", "vaapi=va:$vaapi", "-filter_hw_device", "va") else emptyList()) +
            listOf("-i", source.input.toString(), "-map", "0:v:0", "-map", "0:a:${source.audioTrack ?: 0}?") +
            video +
            listOf("-b:v", "${quality.videoKbps}k", "-maxrate", "${quality.videoKbps * 3 / 2}k", "-bufsize", "${quality.videoKbps * 2}k") +
            listOf(
                "-c:a",
                "aac",
                "-ac",
                "2",
                "-b:a",
                "128k",
                "-sn",
                "-dn",
                "-map_chapters",
                "-1",
                "-movflags",
                "+faststart",
                "-y",
                output.toString(),
            )
    }

    /** `out_time_us=…` from `-progress` (microseconds, despite the name also in out_time_ms) → ms. */
    fun progressMs(line: String): Long? =
        line
            .takeIf { it.startsWith("out_time_us=") || it.startsWith("out_time_ms=") }
            ?.substringAfter('=')
            ?.trim()
            ?.toLongOrNull()
            ?.takeIf { it >= 0 }
            ?.div(MICROS_PER_MS)

    private const val MICROS_PER_MS = 1000
}
