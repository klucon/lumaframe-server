/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.nio.file.Files
import java.nio.file.Path

/**
 * Music: album = a folder with audio files (CD 1 / Disc 2 subfolders are the album's discs), artist =
 * top-level folder (`Artist/Album/`) – an artist item with albums; an album in the library root is standalone and
 * gets its artist from an `Artist - Album` name. Track: number and title from the file name (`01 - Title`, `1-03 Title`);
 * after the analysis they are replaced by the title / track / disc tags (ProbeStore). Loose files in the root form an album
 * named after the library.
 */
class MusicWalker(
    private val stats: WalkStats = WalkStats(),
) {
    fun walk(root: Path): Sequence<ScannedItem> =
        sequence {
            val l = AudioListing.read(root)
            if (l.ignored) return@sequence
            album(root, root, l, discs = emptyList(), artist = null)?.let { yield(it) }
            for (dir in l.dirs) yieldAll(top(root, dir))
        }

    /** One top-level entry (incremental scan). */
    fun walkTop(
        root: Path,
        top: Path,
    ): Sequence<ScannedItem> =
        when {
            !Files.exists(top) -> emptySequence()
            Files.isDirectory(top) -> top(root, top)
            else -> walk(root).filter { item -> item.path == root.toString() }
        }

    /** Top-level folder: an album (it has tracks or discs), otherwise an artist with albums in subfolders. */
    private fun top(
        root: Path,
        dir: Path,
    ): Sequence<ScannedItem> =
        sequence {
            val l = AudioListing.read(dir)
            if (l.ignored) return@sequence
            val discs = l.dirs.filter { AudioNames.isDiscFolder(it.fileName.toString()) }
            val subAlbums = albums(root, dir, l.dirs - discs.toSet(), artist = MediaNames.readable(dir.fileName.toString()))
            val own = album(root, dir, l, discs, artist = null)
            when {
                subAlbums.isNotEmpty() ->
                    yield(
                        artist(
                            dir,
                            l,
                            subAlbums + listOfNotNull(own?.copy(title = MediaNames.readable(dir.fileName.toString()))),
                        ),
                    )
                own != null -> yield(own)
            }
        }

    /** Albums in the artist folder (also deeper, for example Artist/Year/Album). */
    private fun albums(
        root: Path,
        parent: Path,
        dirs: List<Path>,
        artist: String,
    ): List<ScannedItem> =
        dirs.flatMap { dir ->
            val l = AudioListing.read(dir)
            if (l.ignored) return@flatMap emptyList()
            val discs = l.dirs.filter { AudioNames.isDiscFolder(it.fileName.toString()) }
            listOfNotNull(album(root, dir, l, discs, artist)) + albums(root, parent, l.dirs - discs.toSet(), artist)
        }

    private fun artist(
        dir: Path,
        l: AudioListing,
        albums: List<ScannedItem>,
    ) = ScannedItem(
        kind = "artist",
        path = dir.toString(),
        title = MediaNames.readable(dir.fileName.toString()),
        images = l.namedImage("artist", "folder", "poster")?.let { mapOf("poster" to it) }.orEmpty(),
        children = albums,
    )

    private fun album(
        root: Path,
        dir: Path,
        l: AudioListing,
        discs: List<Path>,
        artist: String?,
    ): ScannedItem? {
        val discTracks =
            discs.mapIndexed {
                i,
                d,
                ->
                (AudioNames.discNumber(d.fileName.toString()) ?: (i + 1)) to AudioListing.read(d).audio
            }
        val tracks = l.audio.map { (if (discs.isEmpty()) null else 1) to it } + discTracks.flatMap { (n, files) -> files.map { n to it } }
        if (tracks.isEmpty()) return null
        stats.filesSeen += tracks.size
        val name = if (dir == root) root.fileName.toString() else dir.fileName.toString()
        val parsed = MediaNames.parseTitle(name)
        val split = if (artist == null && dir != root) AudioNames.splitArtist(parsed.title) else null
        val albumArtist = artist ?: split?.first
        return ScannedItem(
            kind = "album",
            path = dir.toString(),
            title = split?.second ?: parsed.title,
            year = parsed.year,
            people = albumArtist?.let { listOf(ScannedPerson("artist", it, null, null)) }.orEmpty(),
            images = mapOf("poster" to (l.image("cover", "folder", "front", "album") ?: EmbeddedCovers.of(tracks.first().second.path))),
            children = tracks.map { (disc, f) -> track(f, disc) },
        )
    }

    private fun track(
        f: AudioEntry,
        disc: Int?,
    ): ScannedItem {
        val parsed = AudioNames.parseTrack(MediaNames.baseName(f.name))
        return ScannedItem(
            kind = "track",
            path = f.path.toString(),
            title = parsed.title,
            season = parsed.disc ?: disc,
            episode = parsed.number,
            files = listOf(ScannedFile(f.path, f.size, f.modified)),
        )
    }
}
