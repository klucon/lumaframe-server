# Supported library types

The library type determines how the server groups files into items, where it reads metadata from, and what the
Media manager offers. The administrator chooses the type when creating a library. The server **does not derive it
from the folder name**.

## Principle: one canonical naming

For each type, the server supports **only one canonical naming** – the same one the Media manager creates and the one
tools like tinyMediaManager create. Variants (`Series 1`, `1x01`, `cd1`…) are not supported as a rule: such files end
up in the list of unidentified files and the Media manager offers renaming them to the canonical form. The scanner is
simpler and more predictable that way. (Some common episode notations inside season folders are recognised, see
`EpisodeNames`.)

## Overview

| Type (API) | Contents | Status |
|---|---|---|
| `movies` | feature films, versions and multi-part movies | supported |
| `shows` | series → seasons → episodes, specials | supported |
| `mixed` | movies and series in one library (e.g. Kids); each folder is recognised separately by fixed rules | supported |
| `music` | artists → albums → tracks | supported |
| `audiobooks` | audiobooks, radio plays, fairy tales; author → title → chapters | supported |
| `videos` | home videos, recordings, downloaded videos (e.g. YouTube); folders without mandatory metadata | supported |
| `photos` | folders = albums, photos and videos | supported |
| `books` | e-books (EPUB, PDF, …) | supported |
| `musicvideos` | clips and concerts | supported (scanned like `videos`) |
| `vod` | video on demand from add-ons, no folders | supported |
| `livetv` | live TV from add-ons, no folders | supported |
| `podcasts` | RSS subscription, episodes downloaded into the folder | planned |
| `comics` | CBZ/CBR, PDF; series → volumes | planned |

`vod` and `livetv` libraries have no folders – add-ons supply the content (M3U/XMLTV playlists, provider add-ons). Recordings are stored in a
recording folder.

Collections, playlists, favourites, "continue watching" and search are **not** library types, but features across
libraries. Kids content is not a type either: it is handled by a kids profile (only selected libraries) and typically
by a separate `mixed` library, because it contains both movies and series.

## Type details

### Movies (`movies`)

| | |
|---|---|
| Folder | `Title (year) [tmdbid-N]/` – the ID in square brackets (`[tmdbid-N]`, `[imdbid-ttN]`); the notations `{tmdb-N}` (Plex) and `[tmdb=N]`, `[tmdbid=N]` (Emby) are read too |
| File | `Title (year) - 1080p.mkv` (quality optional) |
| Versions | several files `Title (year) - <version>.mkv` in one folder (e.g. `- 1080p`, `- 2160p`) → one title, several versions |
| Multi-part | `Title (year) part1.mkv`, `Title (year) part2.mkv` → one title played in order |
| Metadata | `<file>.nfo` and `movie.nfo` (both, for Jellyfin and Emby compatibility) |
| Images | `<file>-poster.jpg`, `<file>-fanart.jpg`, `<file>-clearlogo.png` (optionally `-landscape`, `-clearart`, `-disc`) |
| Extras | subtitles `<file>.<language>[.forced][.sdh].srt/.ass`, `trailers/`, `extras/` |
| Collections | from `<set>` in the NFO |
| Providers | TMDB, IMDb ID, OpenSubtitles |

### Series (`shows`)

| | |
|---|---|
| Structure | `Series (year)/Season 1/Series - S01E01 - Episode title.mkv`; specials in `Season 0` |
| Numbering | `S01E01`; several episodes in a file `S01E01-E02` |
| Seasons by year | YouTube channels (Jellyfin/Plex style): `Channel/Season 2021/Channel - S2021E1001 - Video.mp4` = season 2021, episode 1001 (month and day); videos from the same day are separate episodes |
| Folder without video | without `tvshow.nfo` (e.g. a download archive) it is not a series, only an empty folder finding |
| Metadata | `tvshow.nfo` in the series folder, `<episode>.nfo` for each episode |
| Images | series: `poster.jpg`, `fanart.jpg`, `landscape.jpg`, `clearlogo.png`; episode: `<episode>-thumb.jpg` |
| Missing episodes | optionally shown according to the provider |
| Providers | TMDB, OpenSubtitles |

### Movies and series (`mixed`)

Mixed libraries are a known source of unreliable metadata in other servers. Lumaframe Server therefore recognises
**each first-level folder** by a fixed order of rules; the first one that applies decides:

1. a manual assignment in the Media manager (stored, always wins),
2. `tvshow.nfo` in the folder → **series**; `movie.nfo` or `<file>.nfo` with `<movie>` → **movie**,
3. a `Season N` subfolder or files with `SxxEyy` → **series**,
4. otherwise → **movie** (including versions and `part1`/`part2` parts); non-canonical names → unidentified.

Inside a series or a movie, the same rules apply as for the `shows` and `movies` types (metadata, images, subtitles,
providers). Uncertain cases appear in the list of unidentified files. The client shows the library as one, with a
Movies / Series / All filter.

### Music (`music`)

| | |
|---|---|
| Structure | `Artist/Album (year)/NN - Title.mp3`; multi-disc `D-NN - Title.mp3`; compilations under `Various Artists` |
| Metadata | ID3v2.3/2.4, Vorbis (FLAC, OGG), ASF (WMA), MP4 tags; `album.nfo`, `artist.nfo`; ID3v1 only as a last resort |
| Images | `folder`/`cover` for an album, an embedded cover in a track, `artist`/`fanart` for an artist |
| Features | playlists, lyrics (`.lrc`, LRCLIB add-on) |
| Providers | MusicBrainz, Cover Art Archive |

### Spoken word (`audiobooks`)

| | |
|---|---|
| Structure | `Author/Title (year)/NN - Chapter.mp3`, or a single `Title.m4b` file with chapters |
| Metadata | tags, `album.nfo`; the narrator distinguished from the author |
| Features | listening position per title, playback speed, sleep timer, chapters |

### Photos (`photos`)

Folders = albums, subfolders = nested albums. Every image is a `photo` item, a phone video is a regular `video`.
The capture date, orientation, camera and dimensions are read from EXIF (JPEG), dimensions from PNG. Albums are
browsed by folder, photos in an album by capture date; thumbnails are rotated by EXIF. The web has a full-screen
viewer (arrows, swipe, Esc, slideshow with the space bar) and a timeline by month.

### Books (`books`)

| | |
|---|---|
| Formats | EPUB, AZW3, MOBI, PDF, FB2, DJVU |
| Metadata | OPF: `Book.opf` next to the book, `metadata.opf` (Calibre), the OPF inside an EPUB |
| Features | covers, authors, series and order, downloading each format |

A book = files with the same base name in one folder (`Book.epub` + `Book.mobi` = one book in two formats). A folder
with a single book (a Calibre library `Author/Title (id)/`) may have `metadata.opf` and `cover.jpg`. Otherwise the
cover is `Book.jpg` or the cover inside the EPUB (extracted into the cache on first display). A book without metadata
gets its title from the file; with `Title - Author`, the author is recognised by the author folder. Book files are not
analysed with ffprobe. The web and the API browse books by author and series (series in order); "Unknown"
placeholders are not used as an author and "Surname, Name" is shown as "Name Surname".

### Videos (`videos`)

`Group/Title.mkv` (folder = group, e.g. a YouTube channel); the title from the file or the NFO, the date from the file.
Suitable for home videos and saved YouTube videos.

## Franchises: movies and series from the same world

A movie and a series from the same world can be linked into a **franchise**:
- the series detail shows a "Movies" row, the movie detail a link to the series,
- it works across libraries and inside a `mixed` library,
- links are proposed by title and provider match, **always with confirmation**; manual adding and removal in the Media manager,
- stored in the database and in the NFO (`<set>` for a movie, `<tag>` for a series), so it survives a reinstall.

TMDB collections only know movies, so the movie ↔ series link cannot be taken over automatically.

## Identifiers in folder names

Folders like `Title (2025) [tmdbid-1507275]` (the tinyMediaManager and Jellyfin convention) are recognised directly
by ID. The canonical notation is square brackets: `[tmdbid-N]`, `[imdbid-ttN]`, `[tvdbid-N]`. The scanner also reads
the Plex (`{tmdb-N}`, `{imdb-ttN}`, `{tvdb-N}`) and Emby (`[tmdb=N]`, `[tmdbid=N]`) notations. An ID from the folder
takes precedence over a search by title; only a manual assignment and the NFO override it.

## Common rules

- The library type is fixed; changing the type = a new scan (the watch state is kept).
- One folder may belong to only one library (no duplicate items).
- Unknown files are not dropped: they appear in the list of unidentified files.
- Ignored folders: `.trickplay`, `@eaDir`, `#recycle`, `.deletedByTMM`, hidden folders, an `.ignore` file.
- Moving an item to another library is done by the Media manager with a plan and a backup; the watch state is kept.
