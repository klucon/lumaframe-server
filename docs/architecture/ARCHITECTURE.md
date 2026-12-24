# Lumaframe Server architecture

## Overview

```text
                    ┌──────────────────────────── Lumaframe Server (container) ─────────────────────────────┐
 Lumaframe clients  │                                                                                        │
 (TV, web) ─────────┼─► HTTP API /api/v1 ──► Application services ──► Domain ──► Storage (PostgreSQL)        │
                    │                           │   │                                                        │
 Web interface ─────┼─► static SPA              │   └─────► Playback: decisions, HLS, FFmpeg, live TV         │
                    │                           └─────────► Libraries: scanner, NFO, metadata, images          │
                    │  Task scheduler (scans, maintenance, recording) · Cache (/cache) · Media                 │
                    └────────────────────────────────────────────────────────────────────────────────────────┘
```

## Technology

| Area | Choice | Why |
|---|---|---|
| Language | **Kotlin (JVM 21)** | one language and toolchain with the Lumaframe client; coroutines for concurrent scans and streams |
| HTTP server | **Ktor** | Kotlin-native, coroutines, streamed responses, small overhead |
| Database | **PostgreSQL** (the only one) | concurrent writes, performance with large libraries, JSONB, `unaccent`, one set of migrations |
| Task queue and cache | **PostgreSQL + process memory** | no Redis; the queue survives a restart |
| Database access | plain JDBC + **Flyway** migrations | explicit SQL, controlled migrations |
| Media | **FFmpeg / ffprobe** | the standard; hardware acceleration, tone mapping; runs as a subprocess |
| Web interface | **Svelte 5 (static build)** | light and fast, served by the server itself |
| Build | **Gradle (Kotlin DSL)**, multi-module | the same tool as the client |
| Container | **Eclipse Temurin JRE 21** on Debian + FFmpeg | stable, VAAPI drivers from Debian |

The cost of the JVM is higher memory use than a native binary.

## Modules

| Module | Contents |
|---|---|
| `:server-domain` | core models (library, profile, user, server info); pure Kotlin |
| `:server-platform` | configuration, secrets (`SecretBox`), server identity, password hashing, folder browsing, process and resource helpers |
| `:server-storage` | schema, Flyway migrations, stores and queries, job queue (PostgreSQL) |
| `:server-auth` | setup wizard, accounts, sessions, profiles, device pairing, library access |
| `:server-library` | scanner, file watching, NFO, tags, images, books, photos, renamer and media writer |
| `:server-extensions` | built-in add-ons (TMDB, MusicBrainz, OpenSubtitles, LRCLIB, Wikipedia), add-on registry, catalogs, isolated add-ons, live TV |
| `:server-playback` | transcoding, HLS, FFmpeg commands, live streams, time shift, recording files |
| `:server-api` | Ktor routes, OpenAPI specification, authentication |
| `:server-api-client` | the generated Kotlin client from the OpenAPI contract |
| `:server-app` | start-up, wiring, scheduled tasks, local network discovery |
| `web/` | the web interface (Svelte) |

## Data model (core)

```text
Library ─< LibraryFolder
Library ─< Item (Movie | Series | Season | Episode | MusicArtist | MusicAlbum | Track | Book | Photo | …)
Item ─< MediaFile (versions, parts) ─< streams (video/audio/subtitles)
Item ─< ExternalId (imdb, tmdb, tvdb, musicbrainz …)
Item ─< field values with origin (nfo | tag | provider | user) and lock
Item ─< Image (type, path in the cache or next to the media, origin)
User ─< Profile ─< watch state (position, watched, favourite)
User ─< Device ─< Session
```

Principles:
- **Provenance:** every field knows where it comes from; a user edit or lock is never overwritten by a scan.
- **Identity:** an item is identified by external IDs and its path; renaming a file does not lose the watch state.
- **User state separate from metadata:** resetting a library does not delete history.
- **Everything next to the media:** downloaded images, subtitles and NFO files are stored next to the media;
  existing files are rewritten or renamed only through the Media manager, with a plan and a backup.

## Concurrency and performance

- PostgreSQL handles concurrent scan writes and client reads; long scans write in batches and short transactions,
  so they do not block others.
- Background jobs are taken from a job table (`FOR UPDATE SKIP LOCKED`), without Redis.
- Scans run with a lower priority and in batches; playback and the API always come first.
- FFmpeg runs as a limited subprocess (a limit on concurrent transcodes) and stops when the session ends.
- Images are resized on request and stored in `/cache`.

## Extensibility

Metadata, image, subtitle, lyrics, video-on-demand, live TV and download providers are **add-ons**: they declare
which IDs and media types they support, and the administrator enables, orders and configures them per library.
Built-in add-ons run in the process; catalog add-ons run isolated in a separate runner. See [add-ons](EXTENSIONS.md)
and [isolated add-ons](EXTERNAL-ADDONS.md). The server never loads third-party JARs into its own process.

## Relation to the client

- The Lumaframe client uses the server's `/api/v1` through the generated client.
- The server does not connect to Jellyfin, Emby or Plex.
