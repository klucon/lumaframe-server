/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.storage.CatalogEntry
import cz.klucon.lumaframe.server.storage.CatalogField
import cz.klucon.lumaframe.server.storage.CatalogFile
import cz.klucon.lumaframe.server.storage.CatalogPerson
import cz.klucon.lumaframe.server.storage.CatalogStore
import cz.klucon.lumaframe.server.storage.CatalogSubtitle
import cz.klucon.lumaframe.server.storage.JobQueue
import cz.klucon.lumaframe.server.storage.LibraryCounts
import cz.klucon.lumaframe.server.storage.ScanStatus
import cz.klucon.lumaframe.server.storage.ScanStore
import cz.klucon.lumaframe.server.storage.SetupStore
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Library scan: walks the folders, writes items in batches and deletes what disappeared.
 *
 * Safeguards against losing a library (a lesson from Jellyfin): if a folder is unavailable, or the scan finds no file
 * although the library had items (an unmounted disk, an empty mount point), the scan ends with an error and deletes nothing.
 */
class LibraryScanner(
    private val catalog: CatalogStore,
    private val scansStore: ScanStore,
    private val libraries: SetupStore,
    private val batchSize: Int = DEFAULT_BATCH,
) {
    private val log = LoggerFactory.getLogger(LibraryScanner::class.java)

    fun scan(
        libraryId: Long,
        scanId: Long,
    ) {
        val library = libraries.libraries().firstOrNull { it.id == libraryId }
        val unavailable = library?.folders?.filterNot { Files.isDirectory(Path.of(it)) && Files.isReadable(Path.of(it)) }.orEmpty()
        when {
            library == null -> scansStore.failScan(scanId, "Library does not exist")
            unavailable.isNotEmpty() ->
                scansStore.failScan(
                    scanId,
                    "Folder unavailable: ${unavailable.joinToString()} – no items were deleted",
                )
            else -> {
                scansStore.startScan(scanId)
                walkAndStore(library, scanId)
            }
        }
    }

    private fun walkAndStore(
        library: Library,
        scanId: Long,
    ) {
        val libraryId = library.id
        val stats = WalkStats()
        val walker = LibraryWalker(stats)
        val batch = mutableListOf<CatalogEntry>()
        var found = 0
        var lastProgress = System.nanoTime()
        val paths = scansStore.scan(scanId)?.paths
        val sources =
            if (paths == null) {
                library.folders.asSequence().flatMap { walker.walk(Path.of(it), library.type) }
            } else {
                // incremental: only changed top-level folders, each within its library folder
                paths.asSequence().flatMap { top ->
                    val root = library.folders.map { Path.of(it) }.firstOrNull { Path.of(top).startsWith(it) && Path.of(top) != it }
                    root?.let { walker.walkTop(it, Path.of(top), library.type) } ?: emptySequence()
                }
            }
        run {
            for (item in sources) {
                found += flatten(item, null, batch)
                if (batch.size >= batchSize) {
                    catalog.upsert(libraryId, scanId, batch.toList())
                    batch.clear()
                }
                if (System.nanoTime() - lastProgress > PROGRESS_NANOS) {
                    scansStore.progress(scanId, stats.filesSeen, found)
                    lastProgress = System.nanoTime()
                }
            }
        }
        catalog.upsert(libraryId, scanId, batch)
        scansStore.progress(scanId, stats.filesSeen, found)
        if (paths == null && stats.filesSeen == 0 && catalog.itemCount(libraryId) > 0) {
            scansStore.failScan(scanId, EMPTY_LIBRARY)
        } else {
            val removed =
                if (paths ==
                    null
                ) {
                    catalog.removeUnseen(libraryId, scanId)
                } else {
                    catalog.removeUnseenUnder(libraryId, scanId, paths)
                }
            if (paths == null) scansStore.saveFindings(scanId, stats.unplaced.toList(), stats.emptyFolders.toList())
            scansStore.finishScan(scanId, removed)
            log.info("Library scan '{}': {} files, {} items, {} removed", library.name, stats.filesSeen, found, removed)
        }
    }

    private fun flatten(
        item: ScannedItem,
        parent: String?,
        out: MutableList<CatalogEntry>,
    ): Int {
        out +=
            CatalogEntry(
                kind = item.kind,
                path = item.path,
                parentPath = parent,
                title = item.title,
                year = item.year,
                originalTitle = item.originalTitle,
                plot = item.plot,
                season = item.season,
                episode = item.episode,
                episodeEnd = item.episodeEnd,
                identified = item.identified,
                fromNfo = item.fromNfo,
                ids = item.ids,
                images = item.images,
                files = item.files.map { CatalogFile(it.path.toString(), it.size, it.modified, it.version, it.part) },
                fields = item.fields.mapValues { CatalogField(it.value.json, it.value.source) },
                people = item.people.map { CatalogPerson(it.kind, it.name, it.role, it.imagePath) },
                subtitles = item.subtitles.map { CatalogSubtitle(it.path, it.language, it.forced, it.sdh, it.format) },
                issues = item.issues,
                genres = item.genres,
            )
        return 1 + item.children.sumOf { flatten(it, item.path, out) }
    }

    private companion object {
        const val DEFAULT_BATCH = 500
        const val PROGRESS_NANOS = 1_000_000_000L
        const val EMPTY_LIBRARY =
            "The library folders contain no files although the library had items. Is the disk mounted? No items were deleted."
    }
}

/**
 * Scan scheduling: a request creates a scan and a queued job; one background worker processes them
 * one by one at low thread priority, so the API and playback take precedence.
 */
class ScanService(
    private val catalog: CatalogStore,
    private val scansStore: ScanStore,
    private val jobs: JobQueue,
    private val scanner: LibraryScanner,
) {
    private val log = LoggerFactory.getLogger(ScanService::class.java)
    private val wake = Semaphore(0)

    @Volatile private var running = false

    /** Called after every finished scan (for example to wake up the technical analysis of new files). */
    @Volatile var onScanned: () -> Unit = {}

    /** Requests a library scan ([paths] = only these top-level folders); a pending scan is extended. */
    fun request(
        libraryId: Long,
        paths: List<String>? = null,
    ): ScanStatus {
        val (scanId, created) = scansStore.requestScan(libraryId, paths)
        if (created) {
            jobs.enqueue(JOB_TYPE, """{"libraryId":$libraryId,"scanId":$scanId}""")
            wake.release()
        }
        return scansStore.scan(scanId)!!
    }

    fun latest(): Map<Long, ScanStatus> = scansStore.latestScans()

    fun counts(): Map<Long, LibraryCounts> = catalog.counts()

    /** Libraries that have never been scanned (for example after a server update) are scanned. */
    fun scanNeverScanned(libraryIds: List<Long>) {
        val scanned = scansStore.latestScans().keys
        libraryIds.filter { it !in scanned }.forEach(::request)
    }

    /** Starts the worker; scans interrupted by a restart go back to the queue. */
    fun start() {
        scansStore.abandonRunning()
        running = true
        Thread(::loop, "lumaframe-scan").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    fun stop() {
        running = false
        wake.release()
    }

    private fun loop() {
        while (running) {
            val job = runCatching { jobs.claim("scan") }.getOrNull()
            if (job == null) {
                wake.tryAcquire(IDLE_SECONDS, TimeUnit.SECONDS)
                continue
            }
            val libraryId = NUMBER.find(job.payload.substringAfter("libraryId"))?.value?.toLong()
            val scanId = NUMBER.find(job.payload.substringAfter("scanId"))?.value?.toLong()
            val result =
                runCatching {
                    if (job.type == JOB_TYPE && libraryId != null && scanId != null) scanner.scan(libraryId, scanId)
                }
            result.exceptionOrNull()?.let { e ->
                log.error("Library scan {} failed", libraryId, e)
                scanId?.let { scansStore.failScan(it, e.message ?: e.javaClass.simpleName) }
            }
            // The scan has its own state in library_scan; the job is not retried, the administrator sees the error at the library.
            jobs.complete(job.id)
            runCatching { onScanned() }
        }
    }

    companion object {
        const val JOB_TYPE = "library.scan"

        /**
         * Increase on a scanner change that should fill in data for already scanned libraries
         * (2 = metadata, 3 = genres and languages, 4 = health check,
         * 5 = NFO with a wrong root, 6 = ID in the name in all notations, 7 = book authors).
         */
        const val SCANNER_VERSION = 11
        private const val IDLE_SECONDS = 30L
        private val NUMBER = Regex("\\d+")
    }
}
