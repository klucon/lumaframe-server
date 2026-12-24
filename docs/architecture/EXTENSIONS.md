# Add-ons (plugins and extensions)

## Why

Add-ons make a media server useful (metadata providers, notifications, live TV), but in other servers they are also
the biggest source of problems: they break after a server update, run in the same process with full rights, and
nobody verifies their catalogs. Lumaframe Server wants the benefits without these flaws.

## Extension points

| Point | Examples |
|---|---|
| Metadata provider | TMDB, MusicBrainz |
| Image provider | TMDB, Cover Art Archive |
| Subtitle provider | OpenSubtitles |
| Lyrics provider | LRCLIB |
| Enrichment | Wikipedia (biographies, artist and album descriptions) |
| Video on demand | catalog add-ons for streaming platforms |
| Live TV source | M3U/XMLTV playlists, provider add-ons |
| Downloads | catalog add-ons that download into library folders |

Other media servers are **not** an extension point: the server does not connect Jellyfin, Emby or Plex.

## Three tiers of add-ons

| Tier | What it is |
|---|---|
| **1. Built-in add-ons** | server code shipped in the image; the administrator enables, disables, orders and configures them |
| **2. Verified catalog add-ons** | separate signed packages from the official Lumaframe catalog, with declared permissions |
| **3. Third-party catalogs** | the administrator adds the URL of another catalog; add-ons run isolated and the server warns before installation |

## How an add-on runs

| Option | Pros | Cons |
|---|---|---|
| **A: In the same process (JAR, Kotlin SPI)** | fastest, simple API | an add-on error brings the server down, full rights, breaks on updates |
| **B: Separate process, communication over an HTTP API** | isolation, any language, limited rights and memory, a server update does not break the add-on | more complex installation, communication overhead |

**Decision:** built-in add-ons (tier 1) run in the process, because they are part of the server and are tested with it.
Catalog add-ons (tiers 2 and 3) run **separately per option B**: the add-on runner starts them as sandboxed processes
with limited resources.

## Rules for every add-on

1. **Manifest:** name, version, author, license, extension points, **supported range of the server add-on protocol**.
   The server does not start an incompatible add-on and explains why (no silent breakage after an update).
2. **Permissions declared up front** and confirmed by the administrator on installation:
   network domains, reading libraries, writing next to media, access to users' watch state.
   What an add-on does not declare, it does not get.
3. **Signature:** add-ons from catalogs are signed; the trusted keys are configured locally on the server.
4. **Settings and secrets** (API keys) are managed by the server, stored encrypted and handed to the add-on only at runtime.
5. **Limits:** call timeouts, memory and CPU for isolated add-ons; an add-on failure is logged and does not stop a scan or playback.
6. **Disabling without data loss:** removing an add-on does not delete metadata already stored next to the media.

## Administration

The **Add-ons** section: installed add-ons (enable, disable, order, settings, error log), the catalog (search,
installation, updates, permissions) and catalog management. The order of metadata providers is set per library.
The setup wizard offers the built-in providers.

## Built-in add-ons (tier 1)

- Module `:server-extensions`: `Extension` with an `ExtensionManifest` (id, name, version, author, cs/en description,
  extension points, library types, network domains, settings); extension points are interfaces (`ImageProvider`,
  `MetadataProvider`, …). Built-in add-ons are listed in `BuiltInExtensions`.
- State lives in the `extension` table: a row is created by the first change in the administration; an add-on without
  a row is **disabled**. Settings of type `secret` are encrypted with the server key (`SecretBox`, AES-256-GCM) and the
  API never returns them, only the list of keys that are set. Enabling requires the mandatory settings. Libraries:
  all of a suitable type, or a list; the order is `position`.
- Runtime: `ExtensionRegistry.active(point, library)` returns enabled add-ons in order with a context (settings with
  decrypted secrets only at runtime; an HTTP client limited to HTTPS on the declared domains and subdomains, a 30 s
  timeout, at most 20 MB, no automatic redirects, the server User-Agent). `call()` writes an add-on exception to the
  log (`extension_event`, the last 200 events) and returns null – a scan or playback does not fail.
- Administration API: `GET /api/v1/admin/extensions`, `PATCH …/{id}`, `GET …/{id}/events`, `POST …/{id}/test`.

## Catalog sources

The **official catalog** `https://klucon.github.io/lumaframe-addons/v1/catalog.json` (GitHub repository
klucon/lumaframe-addons) is built into every server: it is added on every start – even when it was deleted directly
in the database – listed first, marked *Official*, and the API refuses to remove it (409 `source-built-in`).

A source is the HTTPS URL of a catalog. The server downloads it when it is added and refreshed: at most 2 MB,
with a timeout, redirects only to the same server. It stores the catalog and keeps the last valid content on error.
Invalid catalog entries are skipped. Add-ons from sources appear on the Catalog tab. Installation and running of
signed add-ons is described in [isolated add-ons](EXTERNAL-ADDONS.md).

```json
{
  "format": 1,
  "name": "Catalog name",
  "extensions": [{
    "id": "example", "name": "Example", "version": "1.0.0",
    "author": "…", "license": "MIT", "homepage": "https://…", "icon": "episodes",
    "description": { "cs": "…", "en": "…" },
    "points": ["video-on-demand"], "libraryTypes": ["movies", "shows"],
    "domains": ["example.org"],
    "changelog": [{ "version": "1.0.0", "date": "2026-11-20", "changes": { "en": ["…"] } }],
    "package": { "url": "https://…/example-1.0.0.zip", "sha256": "…" }
  }]
}
```

## For add-on authors

- The protocol for isolated add-ons is described in [OpenAPI](external-addons.openapi.yaml), so an add-on can be
  written in any JVM language.
- The add-on protocol is versioned independently of the server version.
