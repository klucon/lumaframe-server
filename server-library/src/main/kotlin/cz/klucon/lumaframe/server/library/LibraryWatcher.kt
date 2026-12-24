/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.domain.LibraryType
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import java.nio.file.WatchKey
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Watching libraries for changes. A file change triggers, after [quietMillis] of quiet, an incremental scan of only
 * the affected top-level folder (movie, series); bulk copying is merged into a single scan.
 * inotify does not work on network shares and limits the number of watched folders – hence also a regular full scan
 * (the "library-scan" scheduled task).
 */
class LibraryWatcher(
    private val scans: ScanService,
    private val libraries: () -> List<Library>,
    private val quietMillis: Long = DEFAULT_QUIET_MILLIS,
) {
    private val log = LoggerFactory.getLogger(LibraryWatcher::class.java)
    private val watch = FileSystems.getDefault().newWatchService()
    private val keys = ConcurrentHashMap<WatchKey, Pair<Library, Path>>()
    private val pending = ConcurrentHashMap<Long, MutableSet<String>>()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lumaframe-scan-plan").apply { isDaemon = true } }

    @Volatile private var lastEvent = 0L

    @Volatile private var running = false

    @Volatile private var limitWarned = false

    /** Libraries and their folders at the last registration – a change (new library, different folders) triggers a new registration. */
    @Volatile private var registered: Map<Long, List<String>> = emptyMap()

    fun start() {
        running = true
        refresh()
        Thread(::loop, "lumaframe-watch").apply {
            isDaemon = true
            start()
        }
        scheduler.scheduleWithFixedDelay(::refresh, REFRESH_MINUTES, REFRESH_MINUTES, TimeUnit.MINUTES)
        scheduler.scheduleWithFixedDelay(::refreshIfChanged, CHANGE_CHECK_SECONDS, CHANGE_CHECK_SECONDS, TimeUnit.SECONDS)
    }

    fun stop() {
        running = false
        scheduler.shutdownNow()
        runCatching { watch.close() }
    }

    /** An added, deleted or changed library is watched within [CHANGE_CHECK_SECONDS] s. */
    private fun refreshIfChanged() {
        val now = libraries().associate { it.id to it.folders }
        if (now != registered) refresh()
    }

    /** Re-registers the folders of all libraries (after a library is added or changed). */
    @Synchronized
    fun refresh() {
        keys.keys.forEach { it.cancel() }
        keys.clear()
        val current = libraries()
        registered = current.associate { it.id to it.folders }
        for (library in current.filter { it.type in WATCHED }) {
            for (folder in library.folders.map { Path.of(it) }.filter { Files.isDirectory(it) }) register(library, folder, folder)
        }
        log.debug("Watching for changes: {} folders", keys.size)
    }

    private fun register(
        library: Library,
        root: Path,
        start: Path,
    ) {
        runCatching {
            Files.walkFileTree(
                start,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(
                        dir: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        if (dir != root && MediaNames.ignoredFolder(dir.fileName.toString())) return FileVisitResult.SKIP_SUBTREE
                        keys[dir.register(watch, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY)] = library to root
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        file: Path,
                        exc: IOException,
                    ): FileVisitResult = FileVisitResult.CONTINUE
                },
            )
        }.onFailure { e ->
            if (!limitWarned) {
                limitWarned = true
                log.warn("Cannot watch all folders for changes ({}); the regular scan will pick up changes", e.message)
            }
        }
    }

    private fun loop() {
        while (running) {
            val key = runCatching { watch.poll(POLL_MILLIS, TimeUnit.MILLISECONDS) }.getOrNull()
            if (key != null) handle(key)
            if (pending.isNotEmpty() && System.currentTimeMillis() - lastEvent >= quietMillis) flush()
        }
    }

    private fun handle(key: WatchKey) {
        val (library, root) = keys[key] ?: return key.cancel()
        val dir = key.watchable() as Path
        for (event in key.pollEvents()) {
            lastEvent = System.currentTimeMillis()
            val changed = (event.context() as? Path)?.let { dir.resolve(it) }
            // event queue overflow: we do not know what changed → full scan
            val top = if (event.kind() == OVERFLOW || changed == null) FULL else topLevel(root, changed)?.toString()
            if (top != null) pending.getOrPut(library.id) { ConcurrentHashMap.newKeySet() }.add(top)
            if (event.kind() == ENTRY_CREATE && changed != null && Files.isDirectory(changed)) register(library, root, changed)
        }
        if (!key.reset()) keys.remove(key)
    }

    private fun flush() {
        for (id in pending.keys.toList()) {
            val paths = pending.remove(id) ?: continue
            runCatching { scans.request(id, if (FULL in paths) null else paths.sorted()) }
                .onFailure { log.warn("Could not schedule a scan after a change in library {}: {}", id, it.message) }
        }
    }

    companion object {
        private const val DEFAULT_QUIET_MILLIS = 2_000L
        private const val REFRESH_MINUTES = 30L
        private const val CHANGE_CHECK_SECONDS = 15L
        private const val POLL_MILLIS = 500L
        private const val FULL = "\u0000full"
        private val WATCHED = setOf(LibraryType.MOVIES, LibraryType.SHOWS, LibraryType.MIXED, LibraryType.VIDEOS, LibraryType.MUSIC_VIDEOS)

        /** The top-level folder (or loose file) below the library root; hidden ones are ignored. */
        fun topLevel(
            root: Path,
            changed: Path,
        ): Path? {
            if (!changed.startsWith(root) || changed == root) return null
            val first = root.relativize(changed).getName(0).toString()
            return if (first.startsWith(".")) null else root.resolve(first)
        }
    }
}
