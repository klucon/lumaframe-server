# Media pipeline: scanning, metadata, playback

## 1. Scanning

1. **File discovery:** walking the library folders, ignoring hidden and working files
   (`.trickplay`, `@eaDir`, `#recycle`), honouring an `.ignore` file.
2. **Grouping:** files → items by library type and the **single canonical naming**
   ([library types](LIBRARY-TYPES.md)): `Title (year) [tmdbid-N]/Title (year) - 1080p.mkv`, `… part1/part2`,
   `Series (year)/Season 1/Series - S01E01 - Episode.mkv`, `Artist/Album (year)/NN - Title`.
   Multi-part movies and versions form one title. Non-canonical names → the list of unidentified files.
3. **Technical analysis:** `ffprobe` (container, codecs, HDR/Dolby Vision, tracks, chapters); the result is stored
   and recomputed only when the size or modification time changes. The container image ships `jellyfin-ffmpeg` with
   a pinned version (only the FFmpeg build; Jellyfin itself is not installed); the path is `LUMAFRAME_FFPROBE`.
   The analysis runs in the background after a scan with a low priority; an unreadable file = a "probe-failed"
   finding in the health check.
4. **Local metadata:** NFO (`movie.nfo`, `<file>.nfo`, `tvshow.nfo`, `album.nfo`, `artist.nfo`), embedded tags
   (ID3v2, Vorbis, ASF, MP4), local images (`poster`, `folder`, `fanart`, `backdrop`, `cover`, `<file>-poster`).
5. **Internet sources** according to the library settings: downloaded NFO files, images and subtitles are stored next
   to the media and read locally from then on.
6. **Incremental mode:** change watching (inotify). A change triggers, after 2 s of quiet, a scan of only the affected
   first-level folder (movie, series), and deletions are allowed only inside it; an event overflow = a full scan; on top
   of that a full scan every 6 hours. Measured: a new movie appears in the catalog in under 1 s.

Lessons from real libraries: old ID3v1 tags without diacritics, mojibake in ID3 and outdated NFO files confuse
media servers. The scanner therefore:
- prefers ID3v2 over ID3v1 and uses ID3v1 only as a last resort,
- detects mojibake (CP1250/Latin-1 mistakenly read as UTF-8) and reports it,
- compares names without diacritics only for **matching**, never for **display**.

## 2. Metadata and images

- Precedence: manual edits → NFO → embedded tags → file name; enabled internet providers fill in what is missing
  (the TMDB add-on can optionally overwrite NFO data). Manual edits are never overwritten.
- Every value carries its origin and an optional lock (see the data model).
- Images: local files are only indexed (not copied); thumbnails are created in `/cache`.
- Genres and languages are normalised into canonical keys with translations (handles mixed-language metadata).

## 3. Playback decision

The client sends a **capability profile** (containers, codecs, levels, HDR, maximum resolution and bitrate, subtitles).
The server picks a source and a mode and returns the **reason**:

| Mode | When | Load |
|---|---|---|
| Direct play | the client can play the file as it is | none |
| Direct stream | it can play the codecs, not the container → remux | low |
| Transcode | it cannot play the codec, resolution, bitrate or subtitles | high, hardware acceleration |

Transcoding to HLS (`POST /api/v1/files/{id}/playback`): a complete segment list in 6 s segments (VOD), segments
created on demand; a request for a segment far from where FFmpeg currently is restarts the transcode from there
(`-ss`, `-output_ts_offset`, forced key frames every 6 s). Video is H.264 up to 1920 px, HDR → SDR with tone mapping
(`tonemapx` in jellyfin-ffmpeg, otherwise `zscale`+`tonemap`), audio AAC stereo in the preferred language. A remux
copies the video and uses the segment list from FFmpeg. One transcode per session, at most 2 concurrently; an idle
transcode ends after 60 s and its files are deleted.

- Text subtitles are sent separately (WebVTT); image subtitles (PGS, DVB) are burned in only when necessary.
- HDR → SDR tone mapping happens only when the client cannot display HDR.

## 4. Playback sessions

- The client reports progress (position, pause, stop); the report interval and session end are clearly defined.
- Resume positions and watched state are synchronised between the devices of a profile.
- An abandoned session (the client disappeared) ends after a timeout and the FFmpeg process stops.

## 5. Hardware acceleration

At start-up, the server verifies VAAPI on `/dev/dri/renderD*` with a short test transcode. When it works, decoding
(H.264, HEVC, AV1, VP9, MPEG-2, VC-1), tone mapping (`tonemap_vaapi`), scaling and encoding (`h264_vaapi`) run on the
GPU; other codecs are decoded by the CPU and the frames are uploaded to the GPU. If a GPU transcode fails, the session
switches to the CPU. Measured on an Intel UHD 730: 30 s of 4K HDR → 1080p SDR takes 2 s of CPU time on the GPU vs.
79 s on the CPU.

| Platform | Decoding and encoding | Note |
|---|---|---|
| Intel (iGPU) | VAAPI | `/dev/dri` into the container, the `render` group |
| AMD | VAAPI | `/dev/dri` |
| Others (NVIDIA, Rockchip, Raspberry Pi) | software | not supported by the server yet |
| Docker Desktop (Windows/macOS) | software only | the GPU is not passed into the container |

The server offers only what works on the given hardware.
