# Lumaframe Server

A self-hosted media server for your household. Movies, series, home videos, music, audiobooks and live TV in one
place – played in a browser, on an Android TV with the Lumaframe app, or in the Streamlet app. It runs as a Docker
application on Linux, a NAS or a home server. No subscription, no cloud account.

> **Status: development version.** Features are added quickly, and some screens may differ slightly from the
> documentation.

**Installation:** [INSTALL.md](INSTALL.md) · **Documentation:** [docs.klucon.cz/lumaframe-server](https://docs.klucon.cz/lumaframe-server/)

## Highlights

- **No paywall on core features.** Hardware transcoding, remote access and apps are not paid premium features.
- **Everything next to your media.** NFO files, images and subtitles live right next to the video. The library and the
  clients work with local data and do not use your internet connection needlessly.
- **A media manager on the server.** Downloading metadata, images and subtitles, renaming by templates with a preview
  and undo, manual identification by ID (TMDB…) including season and episode, library checks.
- **Convenient.** Pairing a TV with a code, clear settings and good defaults.
- **Open.** Free software, a documented API (OpenAPI 3.1), no mandatory cloud account, no telemetry.

| Area | Status |
|---|---|
| Movies (versions, multi-part movies), series, mixed libraries | done |
| Home videos, saved YouTube videos, music videos | done |
| Music and spoken word (audiobooks, radio plays) | done |
| Photos, e-books | done |
| Live TV (IPTV playlists, provider add-ons) with a guide, reminders, recording and time shift | done |
| Video libraries from add-ons | done |
| Multiple users, profiles with a PIN, kids profiles with selected libraries | done |
| Transcoding with Intel/AMD graphics (VAAPI) or the CPU | done |
| Podcasts, comics | planned |

## Clients

- **Web** – directly at the server address, also on a phone.
- **Android TV** – the Lumaframe app, available for download at [klucon.cz/lumaframe-client](https://klucon.cz/lumaframe-client/).
- **Streamlet** – a module for the Streamlet app.

## Development

Requirements: JDK 21, Node.js 22, PostgreSQL for integration tests.

```bash
./gradlew build                 # compile, tests, ktlint, detekt; builds the web interface too
./gradlew :server-app:run       # server at http://localhost:8095 – the setup wizard on first open
(cd web && npm run dev)         # web development with hot reload (API via LUMAFRAME_DEV_API)
```

Database integration tests run when `LUMAFRAME_TEST_DATABASE_URL` points to a PostgreSQL database whose name ends
with `_test` or `_dev` (the tests wipe it). See [development guidelines](docs/development/GUIDELINES.md).

## Documentation

The complete documentation – user guide, REST API reference and the add-on developer guide with a step-by-step
tutorial – is at **[docs.klucon.cz/lumaframe-server](https://docs.klucon.cz/lumaframe-server/)**. Technical documents
in this repository:

| Document | Contents |
|---|---|
| [User guide](https://docs.klucon.cz/lumaframe-server/) (online) | installation, first run, libraries, playback, live TV, add-ons, administration |
| [Developer guide](https://docs.klucon.cz/lumaframe-server/develop/) (online) | REST API reference, writing and publishing add-ons |
| [Installation](INSTALL.md) | quick start with Docker Compose |
| [Architecture](docs/architecture/ARCHITECTURE.md) | components, technology, data model |
| [Library types](docs/architecture/LIBRARY-TYPES.md) | structure, metadata and images for each library type |
| [Media pipeline](docs/architecture/MEDIA-PIPELINE.md) | scanning, metadata, playback and transcoding |
| [API](docs/architecture/API.md) | API principles, the contract, authentication |
| [Add-ons](docs/architecture/EXTENSIONS.md) | extension points, tiers, isolation, permissions, catalogs |
| [Isolated add-ons](docs/architecture/EXTERNAL-ADDONS.md) | the add-on runner, signing, protocol |
| [Deployment](docs/deployment/DEPLOYMENT.md) | configuration reference, volumes, reverse proxy, discovery |
| [Security](docs/security/SECURITY.md) | threat model, accounts, profiles, reporting vulnerabilities |
| [Development guidelines](docs/development/GUIDELINES.md) | building, testing, code style |

## License

[GNU AGPL-3.0-or-later](LICENSE) · © 2026 Ondřej Klučka
