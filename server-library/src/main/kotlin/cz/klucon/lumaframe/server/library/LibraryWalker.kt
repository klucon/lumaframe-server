/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import cz.klucon.lumaframe.server.domain.LibraryType
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant

/** A media file (a version or part of a title). */
data class ScannedFile(
    val path: Path,
    val size: Long,
    val modified: Instant,
    val version: String? = null,
    val part: Int = 1,
)

/** An item found by the scan; a series contains seasons and those contain episodes ([children]). */
data class ScannedItem(
    val kind: String,
    val path: String,
    val title: String,
    val year: Int? = null,
    val originalTitle: String? = null,
    val plot: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val episodeEnd: Int? = null,
    val identified: Boolean = true,
    val fromNfo: Boolean = false,
    val ids: Map<String, String> = emptyMap(),
    val images: Map<String, String> = emptyMap(),
    val files: List<ScannedFile> = emptyList(),
    val children: List<ScannedItem> = emptyList(),
    val fields: Map<String, FieldValue> = emptyMap(),
    val people: List<ScannedPerson> = emptyList(),
    val subtitles: List<ScannedSubtitle> = emptyList(),
    val issues: Map<String, String> = emptyMap(),
    /** canonical genre key → original text */
    val genres: Map<String, String> = emptyMap(),
)

/** Scan progress counters (read from another thread to display progress). */
class WalkStats {
    @Volatile var filesSeen = 0

    /** Videos that cannot be filed (for example an episode without SxxEyy) – input for the health check; at most [MAX_FINDINGS]. */
    val unplaced: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    /** Folders without a video (only NFO/images or completely empty). */
    val emptyFolders: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    fun unplaced(path: Path) {
        if (unplaced.size < MAX_FINDINGS) unplaced += path.toString()
    }

    fun empty(path: Path) {
        if (emptyFolders.size < MAX_FINDINGS) emptyFolders += path.toString()
    }

    /**
     * A series folder without a single video (since the [seenBefore] state) and without tvshow.nfo – for example a download
     * archive – is not a series, only an empty folder finding.
     */
    fun noVideoSince(
        seenBefore: Int,
        dir: Path,
        hasNfo: Boolean,
    ): Boolean = (filesSeen == seenBefore && !hasNfo).also { if (it) empty(dir) }

    companion object {
        const val MAX_FINDINGS = 500
    }
}

/**
 * Walks a library folder according to its type (LIBRARY-TYPES.md). Returns items one by one (a sequence), so
 * a library with 100,000 movies is never held in memory as a whole. A folder with a `.ignore` file is skipped.
 */
class LibraryWalker(
    private val stats: WalkStats = WalkStats(),
) {
    private class Entry(
        val path: Path,
        val name: String,
        val size: Long,
        val modified: Instant,
    )

    private class Listing(
        val dirs: List<Path>,
        val files: List<Entry>,
        val ignored: Boolean,
    ) {
        val byName: Map<String, Entry> by lazy { files.associateBy { it.name.lowercase() } }

        fun image(vararg stems: String): String? =
            stems
                .firstNotNullOfOrNull { stem -> MediaNames.IMAGE_EXTENSIONS.firstNotNullOfOrNull { byName["${stem.lowercase()}.$it"] } }
                ?.path
                ?.toString()
    }

    fun walk(
        root: Path,
        type: LibraryType,
    ): Sequence<ScannedItem> =
        when (type) {
            LibraryType.MOVIES -> movies(root, recurse = true, top = true)
            LibraryType.SHOWS -> shows(root)
            LibraryType.MIXED -> mixed(root)
            LibraryType.VIDEOS, LibraryType.MUSIC_VIDEOS -> videos(root)
            LibraryType.AUDIOBOOKS -> AudiobookWalker(stats).walk(root)
            LibraryType.MUSIC -> MusicWalker(stats).walk(root)
            LibraryType.BOOKS -> BookWalker(stats).walk(root)
            LibraryType.PHOTOS -> PhotoWalker(stats).walk(root)
            else -> emptySequence() // music, books, photos… have their own walkers
        }

    /**
     * Only one top-level entry of the library (a movie/series folder or a loose file in the root) – for an incremental
     * scan after a change. A vanished path returns nothing, so the scan removes its items.
     */
    fun walkTop(
        root: Path,
        top: Path,
        type: LibraryType,
    ): Sequence<ScannedItem> {
        val isDir = Files.isDirectory(top)
        return when {
            !Files.exists(top) -> emptySequence()
            type == LibraryType.AUDIOBOOKS -> AudiobookWalker(stats).walkTop(root, top)
            type == LibraryType.MUSIC -> MusicWalker(stats).walkTop(root, top)
            type == LibraryType.BOOKS -> BookWalker(stats).walkTop(root, top)
            type == LibraryType.PHOTOS -> PhotoWalker(stats).walkTop(root, top)
            !isDir -> rootFile(root, top, type)
            type == LibraryType.SHOWS -> listOfNotNull(series(top)).asSequence()
            type == LibraryType.MIXED -> if (isSeries(top)) listOfNotNull(series(top)).asSequence() else movies(top, recurse = true)
            type == LibraryType.MOVIES -> movies(top, recurse = true)
            type == LibraryType.VIDEOS || type == LibraryType.MUSIC_VIDEOS -> videos(top)
            else -> emptySequence()
        }
    }

    /** A loose file in the library root: the root is walked without subfolders and the item with this file is taken. */
    private fun rootFile(
        root: Path,
        file: Path,
        type: LibraryType,
    ): Sequence<ScannedItem> {
        val candidates =
            when (type) {
                LibraryType.MOVIES, LibraryType.MIXED -> movies(root, recurse = false)
                LibraryType.VIDEOS, LibraryType.MUSIC_VIDEOS -> videos(root).filter { Path.of(it.path).parent == root }
                else -> emptySequence()
            }
        return candidates.filter { item -> item.path == file.toString() || item.files.any { it.path == file } }
    }

    private fun listing(dir: Path): Listing {
        val dirs = mutableListOf<Path>()
        val files = mutableListOf<Entry>()
        var ignored = false
        runCatching {
            Files.newDirectoryStream(dir).use { stream ->
                for (child in stream) {
                    val name = child.fileName.toString()
                    val attrs = runCatching { Files.readAttributes(child, BasicFileAttributes::class.java) }.getOrNull() ?: continue
                    when {
                        name == ".ignore" -> ignored = true
                        attrs.isDirectory -> if (!MediaNames.ignoredFolder(name) && FolderLoops.enter(dir, child)) dirs.add(child)
                        attrs.isRegularFile &&
                            !name.startsWith(
                                ".",
                            ) -> files.add(Entry(child, name, attrs.size(), attrs.lastModifiedTime().toInstant()))
                    }
                }
            }
        }
        dirs.sort()
        files.sortBy { it.name }
        return Listing(dirs, files, ignored)
    }

    private fun movies(
        dir: Path,
        recurse: Boolean,
        top: Boolean = false,
    ): Sequence<ScannedItem> =
        sequence {
            val l = listing(dir)
            if (l.ignored) return@sequence
            val videos = l.files.filter { MediaNames.isVideo(it.name) }
            stats.filesSeen += videos.size
            if (!top && videos.isEmpty() && l.dirs.none { !MediaNames.isExtrasFolder(it.fileName.toString()) }) stats.empty(dir)
            val parsed = videos.map { it to MediaNames.parseTitle(MediaNames.baseName(it.name)) }
            val groups = parsed.groupBy { (file, p) -> if (p.canonical) "${p.title.lowercase()}|${p.year}" else file.name }
            val folder = MediaNames.parseTitle(dir.fileName?.toString().orEmpty())
            for (group in groups.values) yield(movie(dir, l, group, folder, ownsDir = groups.size == 1))
            if (recurse) {
                for (sub in l.dirs) if (!MediaNames.isExtrasFolder(sub.fileName.toString())) yieldAll(movies(sub, recurse = true))
            }
        }

    private fun movie(
        dir: Path,
        l: Listing,
        group: List<Pair<Entry, ParsedTitle>>,
        folder: ParsedTitle,
        ownsDir: Boolean,
    ): ScannedItem {
        val (first, p) = group.minBy { (f, t) -> t.part * PART_ORDER + f.name.length }
        val owns = ownsDir && folder.canonical && p.canonical && folder.title.equals(p.title, ignoreCase = true) && folder.year == p.year
        val bases = group.map { MediaNames.baseName(it.first.name) }
        val (nfo, nfoIssue) = movieNfo(l, bases, owns)
        return ScannedItem(
            kind = "movie",
            path = (if (owns) dir else first.path).toString(),
            title = nfo?.title ?: p.title,
            year = nfo?.year ?: p.year,
            originalTitle = nfo?.originalTitle,
            plot = nfo?.plot,
            identified = p.canonical || nfo?.ids?.isNotEmpty() == true,
            fromNfo = nfo?.title != null,
            ids = (if (owns) folder.ids else emptyMap()) + p.ids + nfo?.ids.orEmpty(),
            images = movieImages(l, bases, owns),
            fields = ItemMetadata.fields(nfo, p.title, p.year),
            people = ItemMetadata.people(nfo, dir),
            subtitles = ItemMetadata.subtitles(l.files.map { it.path }, bases),
            issues =
                ItemMetadata.issues(nfo, if (owns) folder.year else p.year) +
                    ItemMetadata.orphanSubtitles(l.files.map { it.path }, bases, owns) + nfoIssue,
            genres = ItemMetadata.genres(nfo),
            files =
                group
                    .map { (f, t) ->
                        ScannedFile(f.path, f.size, f.modified, t.version, t.part)
                    }.sortedWith(compareBy({ it.part }, { it.version })),
        )
    }

    /** Movie NFO: `<file>.nfo` (for parts, the first part), for a movie in its own folder also `movie.nfo`. */
    private fun movieNfo(
        l: Listing,
        bases: List<String>,
        owns: Boolean,
    ): Pair<NfoData?, Map<String, String>> {
        val file = bases.firstNotNullOfOrNull { l.byName["${it.lowercase()}.nfo"] } ?: l.byName["movie.nfo"]?.takeIf { owns }
        return readNfoOfKind(file?.path, "movie")
    }

    /** Images `<file>-poster.jpg` …; generic names (poster.jpg, fanart.jpg) only for a movie in its own folder. */
    private fun movieImages(
        l: Listing,
        bases: List<String>,
        owns: Boolean,
    ): Map<String, String> =
        MOVIE_IMAGES
            .mapNotNull { (kind, suffix, generic) ->
                val stems = bases.map { "$it-$suffix" } + if (owns) generic else emptyList()
                l.image(*stems.toTypedArray())?.let { kind to it }
            }.toMap()

    private fun shows(root: Path): Sequence<ScannedItem> =
        sequence {
            val l = listing(root)
            if (l.ignored) return@sequence
            val loose = l.files.filter { MediaNames.isVideo(it.name) }
            stats.filesSeen += loose.size
            loose.forEach { stats.unplaced(it.path) } // episodes outside a series folder cannot be filed reliably
            for (dir in l.dirs) series(dir)?.let { yield(it) }
        }

    private fun series(dir: Path): ScannedItem? {
        val l = listing(dir)
        if (l.ignored) return null
        val seenBefore = stats.filesSeen
        val episodes = mutableListOf<ScannedItem>()
        collectEpisodes(l, episodes)
        val parsed = MediaNames.parseTitle(dir.fileName.toString())
        val (nfo, nfoIssue) = readNfoOfKind(l.byName["tvshow.nfo"]?.path, "tvshow")
        val seasons =
            episodes
                .groupBy { it.season!! }
                .toSortedMap()
                .map { (number, eps) -> season(dir, l, number, eps) }
        return ScannedItem(
            kind = "series",
            path = dir.toString(),
            title = nfo?.title ?: parsed.title,
            year = nfo?.year ?: parsed.year,
            originalTitle = nfo?.originalTitle,
            plot = nfo?.plot,
            identified = parsed.canonical || nfo?.ids?.isNotEmpty() == true,
            fromNfo = nfo?.title != null,
            fields = ItemMetadata.fields(nfo, parsed.title, parsed.year),
            people = ItemMetadata.people(nfo, dir),
            issues =
                ItemMetadata.issues(nfo, parsed.year) + nfoIssue +
                    (if (seasons.isEmpty()) mapOf("no-episodes" to "The series folder contains no episode with SxxEyy") else emptyMap()),
            genres = ItemMetadata.genres(nfo),
            ids = parsed.ids + nfo?.ids.orEmpty(),
            images =
                buildMap {
                    l.image("poster", "folder", "cover")?.let { put("poster", it) }
                    l.image("fanart", "backdrop")?.let { put("fanart", it) }
                    l.image("clearlogo", "logo")?.let { put("logo", it) }
                    l.image("landscape", "banner")?.let { put("landscape", it) }
                },
            children = seasons,
        ).takeUnless { stats.noVideoSince(seenBefore, dir, hasNfo = "tvshow.nfo" in l.byName) }
    }

    private fun season(
        seriesDir: Path,
        seriesListing: Listing,
        number: Int,
        episodes: List<ScannedItem>,
    ): ScannedItem {
        val dirs =
            episodes
                .map {
                    Path
                        .of(
                            it.files
                                .first()
                                .path
                                .toString(),
                        ).parent
                }.distinct()
        val seasonDir = dirs.singleOrNull()?.takeIf { it != seriesDir && MediaNames.seasonFolder(it.fileName.toString()) != null }
        val own = seasonDir?.let { listing(it) }
        val padded = "season%02d".format(number)
        val poster =
            seriesListing.image("$padded-poster", if (number == 0) "season-specials-poster" else padded) ?: own?.image("poster", "folder")
        return ScannedItem(
            kind = "season",
            // a season without its own folder gets an unambiguous helper path
            path = seasonDir?.toString() ?: "$seriesDir#S$number",
            title = if (number == 0) "Specials" else "Season $number",
            season = number,
            images = poster?.let { mapOf("poster" to it) }.orEmpty(),
            children = episodes.sortedWith(compareBy({ it.episode }, { it.path })),
        )
    }

    private fun collectEpisodes(
        l: Listing,
        out: MutableList<ScannedItem>,
        season: Int? = null,
    ) {
        val videos = l.files.filter { MediaNames.isVideo(it.name) }
        stats.filesSeen += videos.size
        // In a season folder an episode number at the start of the name is enough (`Season 01/27 Rukojmí v Bella Vista.mp4`).
        val placed =
            videos.mapNotNull { f ->
                val base = MediaNames.baseName(f.name)
                // In a season folder a number at the start wins (`E40 - Babička + S14E12 - Boty`), then SxxEyy, then `(E03)`.
                EpisodeNames.place(base, season)?.let { f to it }
            }
        (videos - placed.map { it.first }.toSet()).forEach { stats.unplaced(it.path) }
        // Several files of the same episode = versions; for seasons by year (YouTube) every file is its own episode.
        val groups =
            placed.groupBy { (f, e) ->
                EpisodeKey(e.season, e.episode, e.episodeEnd, f.path.takeIf { MediaNames.isYearSeason(e.season) })
            }
        for ((key, group) in groups) {
            val (file, ep) = group.first()
            val stem = MediaNames.baseName(file.name)
            val (nfo, nfoIssue) = readNfoOfKind(l.byName["${stem.lowercase()}.nfo"]?.path, "episodedetails")
            out +=
                ScannedItem(
                    kind = "episode",
                    path = file.path.toString(),
                    title = nfo?.title ?: ep.title ?: "Episode ${key.episode}",
                    plot = nfo?.plot,
                    season = key.season,
                    episode = key.episode,
                    episodeEnd = key.episodeEnd,
                    fromNfo = nfo?.title != null,
                    fields = ItemMetadata.fields(nfo, ep.title ?: "Episode ${key.episode}", null),
                    people = ItemMetadata.people(nfo, file.path.parent),
                    subtitles = ItemMetadata.subtitles(l.files.map { it.path }, group.map { MediaNames.baseName(it.first.name) }),
                    issues = ItemMetadata.issues(nfo, null) + nfoIssue,
                    genres = ItemMetadata.genres(nfo),
                    ids = nfo?.ids.orEmpty(),
                    images = l.image("$stem-thumb", "$stem-landscape", stem)?.let { mapOf("thumb" to it) }.orEmpty(),
                    files =
                        group.map { (f, _) ->
                            ScannedFile(f.path, f.size, f.modified, MediaNames.parseTitle(MediaNames.baseName(f.name)).version)
                        },
                )
        }
        for (sub in l.dirs) {
            if (MediaNames.isExtrasFolder(sub.fileName.toString())) continue
            val sl = listing(sub)
            if (!sl.ignored) collectEpisodes(sl, out, MediaNames.seasonFolder(sub.fileName.toString()))
        }
    }

    /** Mixed library: each top-level folder according to a fixed order of rules (LIBRARY-TYPES.md). */
    private fun mixed(root: Path): Sequence<ScannedItem> =
        sequence {
            val l = listing(root)
            if (l.ignored) return@sequence
            yieldAll(movies(root, recurse = false, top = true))
            for (dir in l.dirs) {
                if (isSeries(dir)) series(dir)?.let { yield(it) } else yieldAll(movies(dir, recurse = true))
            }
        }

    private fun isSeries(dir: Path): Boolean {
        val l = listing(dir)
        return when {
            "tvshow.nfo" in l.byName -> true
            "movie.nfo" in l.byName -> false
            l.files.any { it.name.endsWith(".nfo", ignoreCase = true) && Nfo.read(it.path)?.kind == "movie" } -> false
            else ->
                l.dirs.any { MediaNames.seasonFolder(it.fileName.toString()) != null } ||
                    l.files.any { MediaNames.isVideo(it.name) && MediaNames.parseEpisode(MediaNames.baseName(it.name)) != null }
        }
    }

    /** Video library (for example YouTube): every video is an item, the title from the file name or the NFO. */
    private fun videos(dir: Path): Sequence<ScannedItem> =
        sequence {
            val l = listing(dir)
            if (l.ignored) return@sequence
            for (f in l.files.filter { MediaNames.isVideo(it.name) }) {
                stats.filesSeen++
                val base = MediaNames.baseName(f.name)
                val nfo = l.byName["${base.lowercase()}.nfo"]?.let { Nfo.read(it.path) }
                yield(
                    ScannedItem(
                        kind = "video",
                        path = f.path.toString(),
                        title = nfo?.title ?: base,
                        year = nfo?.year,
                        plot = nfo?.plot,
                        fromNfo = nfo?.title != null,
                        fields = ItemMetadata.fields(nfo, base, null),
                        subtitles = ItemMetadata.subtitles(l.files.map { it.path }, listOf(base)),
                        issues = ItemMetadata.issues(nfo, null),
                        genres = ItemMetadata.genres(nfo),
                        ids = nfo?.ids.orEmpty(),
                        images = l.image("$base-thumb", "$base-poster", base)?.let { mapOf("thumb" to it) }.orEmpty(),
                        files = listOf(ScannedFile(f.path, f.size, f.modified)),
                    ),
                )
            }
            for (sub in l.dirs) yieldAll(videos(sub))
        }

    private data class EpisodeKey(
        val season: Int,
        val episode: Int,
        val episodeEnd: Int?,
        val file: Path?,
    )

    private companion object {
        const val PART_ORDER = 1000

        /** image kind, `<file>-…` suffix, generic names in the movie folder */
        val MOVIE_IMAGES =
            listOf(
                Triple("poster", "poster", listOf("poster", "folder", "cover")),
                Triple("fanart", "fanart", listOf("fanart", "backdrop")),
                Triple("logo", "clearlogo", listOf("clearlogo", "logo")),
                Triple("landscape", "landscape", listOf("landscape")),
            )
    }
}
