# Isolated add-ons

A format 1 catalog can offer an optional add-on as a signed ZIP. The administrator confirms the network domains
and the installation stores the add-on as disabled. Its settings are managed together with the built-in add-ons.
Values of type `secret` use the existing encrypted secret storage. The first supported extension point is
`video-on-demand`, available from the administrator's main profile.

## Deploying the runner

On a Linux host, prepare JRE 21 with the `jdk.httpserver` module, Python 3, bubblewrap and a user systemd
instance with cgroup limit management. Run the runner under an unprivileged account with the same UID that
Lumaframe uses. Use a writable directory reserved for add-ons.

```sh
python3 tools/addons/runner.py --directory /srv/lumaframe/addons --java-home /opt/jdk-21
```

For permanent operation, run this command as a user systemd service. In Lumaframe, set
`LUMAFRAME_ADDON_DIRECTORY` to the same directory. With a Docker deployment, mount this directory as a
separate writable volume, for example at `/addons`, and set `LUMAFRAME_ADDON_DIRECTORY=/addons`.
The runner listens on `runtime.sock` in this directory. The files in the directory are managed exclusively by
Lumaframe and the runner.

The runner creates Unix sockets and separate Linux namespaces for each process. It gives the add-on the JRE,
the package libraries read-only, basic system libraries and a private temporary space. A systemd scope limits
memory to 384 MiB, CPU to one core and the number of tasks to 64. Network access goes through a local CONNECT
proxy, only to port 443 of the declared domains and to public IP addresses obtained from DNS. Application calls
over HTTP have a timeout and a maximum response size. Operational settings are given only to the process of the
add-on in question.

### Download add-ons

An add-on with the `downloads` point (protocol 3) downloads into library folders. It needs more from the host than
other add-ons. The runner grants it only when the host explicitly allows it:

```sh
python3 tools/addons/runner.py --directory /srv/lumaframe/addons --java-home /opt/jdk-21 \
  --tool ffmpeg=/usr/bin/ffmpeg --tool node=/usr/bin/node \
  --folder /media/youtube=/srv/media/youtube \
  --max-memory 2048 --max-cpus 2
```

- `--tool name=path` makes a server program (`ffmpeg`, `ffprobe`, `node`) available read-only as
  `/tools/<name>`. The add-on gets it only when it lists it in its signed manifest (`tools`).
- `--folder server=host` allows writing into a library folder. On the left is the path as Lumaframe knows it
  (in Docker, the path inside the container), on the right the real path on the host. The add-on gets only the
  folders the administrator selects for it, and in the sandbox it sees them under the server path. The runner
  rejects links and `..` outside an allowed folder.
- `--max-memory` and `--max-cpus` are ceilings. The add-on requests resources in its manifest (`resources`) and
  gets at most the ceiling. The task limit is 256.
- Network connections of a download add-on last as long as data flows. They end after 120 s without a transfer,
  not after a fixed limit.
- Domains in protocol 3 may have the form `*.example.com` (any subdomain, not the domain itself). Video servers
  often have changing names.

The administrator confirms these permissions on installation. A version that changes them is not updated automatically.

#### Items and schedule

A download add-on describes in its manifest the items the administrator manages, for example watched channels:

```json
"items": {
  "label": {"cs": "Kanály", "en": "Channels"},
  "title": "name",
  "interval": "interval",
  "groups": [{"id": "quality", "label": {"cs": "Kvalita a titulky", "en": "Quality and subtitles"}}],
  "settings": [
    {"key": "name", "type": "text", "required": "true", "label": {"en": "Name"}},
    {"key": "folder", "type": "folder", "required": "true", "label": {"en": "Target folder"}},
    {"key": "interval", "type": "number", "default": "24", "label": {"en": "Check every (hours)"}},
    {"key": "height", "type": "choice", "default": "1080", "page": "quality", "options": [{"value": "720"}, {"value": "1080"}]}
  ]
}
```

Each item has its own values. A new item takes the default values. `title` is the setting shown as the name in the
list. `interval` is a numeric setting with the check interval in hours (without it, once a day). `groups` arranges
the settings in the form (by `page`). The `folder` type is allowed only in items and must lie inside a folder of one
of the server libraries. The server stores the items, and the **Downloads** task (every 15 minutes) hands the add-on
the items whose interval has passed (`/v1/download-start`). It then reads the state (`/v1/download-status`) and
writes the result to the items. Folders with new files are rescanned. The "Download now" button starts an item
immediately. While downloading, the add-on keeps getting the same set of folders, so editing items does not restart it.

## Signature and package

The Lumaframe publisher key `lumaframe-2026` ships with the server. For other publishers, store a trusted Ed25519
public key in X.509 SubjectPublicKeyInfo format as `addon-keys/<keyId>.der` in the Lumaframe configuration
directory. Verify the public key with the publisher before adding it. The private key stays with the publisher.
Trust is determined by the local set of keys.

Besides `url` and `sha256`, `package` in the catalog also has `keyId`, `descriptor` and `signature`.
`descriptor` contains the exact UTF-8 JSON bytes in Base64, `signature` is their Ed25519 signature in Base64.
The JSON defines the manifest, protocol compatibility, permissions, the ZIP URL and digest, and the Java entry point.

```json
{
  "id": "example",
  "name": "Example video library",
  "version": "0.1.0",
  "author": "Publisher",
  "license": "AGPL-3.0-or-later",
  "homepage": "https://example.org/addon",
  "description": {"en": "Example video library"},
  "apiVersion": 1,
  "points": ["video-on-demand"],
  "domains": ["example.org"],
  "url": "https://example.org/releases/example-0.1.0.zip",
  "sha256": "<the real SHA-256 of the ZIP>",
  "runtime": {
    "mainClass": "org.example.addon.Main",
    "envPrefix": "EXAMPLE",
    "tokenEnv": "EXAMPLE_TOKEN",
    "bindEnv": "EXAMPLE_BIND",
    "portEnv": "EXAMPLE_PORT"
  },
  "settings": [
    {"key": "password", "type": "secret", "required": true,
     "env": "EXAMPLE_PASSWORD", "label": {"cs": "Heslo", "en": "Password"}}
  ]
}
```

### Settings pages are defined by the add-on

In the administration, each add-on has its own page (`#/admin/extensions/<id>/<page>`) with a side menu. The add-on
defines the menu parts with the `pages` field in the signed descriptor; the server always adds only the system parts
**Updates**, **Log** and **About**. Every setting must then have a `page` with the ID of one of the pages.

```json
"pages": [
  {"id": "account", "icon": "key", "label": {"cs": "Účet", "en": "Account"},
   "help": {"cs": "Přihlášení k předplatnému.", "en": "Subscription sign-in."}},
  {"id": "playback", "icon": "play", "label": {"cs": "Přehrávání", "en": "Playback"}},
  {"id": "live", "icon": "tv", "label": {"cs": "Živá TV", "en": "Live TV"},
   "widgets": ["live-categories", "live-stream"]}
],
"settings": [
  {"key": "email", "type": "secret", "page": "account", "required": true, "env": "EXAMPLE_EMAIL",
   "label": {"cs": "E-mail", "en": "E-mail"}},
  {"key": "quality", "type": "choice", "page": "playback", "default": "auto", "env": "EXAMPLE_QUALITY",
   "label": {"cs": "Kvalita", "en": "Quality"},
   "options": [{"value": "auto", "label": {"cs": "Automaticky", "en": "Automatic"}},
               {"value": "hd", "label": {"cs": "Full HD", "en": "Full HD"}, "help": {"cs": "Víc dat", "en": "More data"}}]},
  {"key": "subtitles", "type": "boolean", "page": "playback", "default": "true", "env": "EXAMPLE_SUBTITLES",
   "label": {"cs": "Titulky", "en": "Subtitles"}}
]
```

- At most 8 pages and 40 settings. `icon` is an icon from the web's built-in set (unknown → a generic one).
- Setting types: `secret`, `text`, `url`, `urls`, `boolean`, `number`, `choice` (with `options`). Optionally
  `default` (not for `secret`; for `choice` one of the options) and `help`. The add-on receives the value in the
  `env` variable as text (`true`/`false`, a number, the option value).
- The administrator can disable a line of a `urls` setting: it stays stored with the `#off ` prefix, the add-on gets
  only enabled lines and has no network access to the disabled address. When all are disabled, the value counts as empty.
- `widgets` inserts server blocks into the page: `vod-categories` (video-on-demand category selection, only with the
  `video-on-demand` point), `live-categories` (station categories and loading stations/guide) and `live-stream`
  (stream quality and the number of concurrent connections – server options the add-on does not read), both only
  with the `live-tv` point.
- Without `pages` (older add-ons), the administration derives the pages from the add-on's settings and points.

`PUT /api/v1/admin/extensions/{id}/server-options` stores the server options of an individual add-on
(`server.autoUpdate`, `server.live.quality` = `addon` | `highest`, `server.live.maxConnections` = 1–20).

Creating the catalog object:

```sh
python3 tools/addons/sign.py descriptor.json example-0.1.0.zip publisher.pem publisher
```

Releasing a new version with a single command – it reads the manifest from the package, checks that the version is
newer than in the catalog, copies the package, builds the descriptor (manifest fields + `runtime`, `settings`, `pages`
and permissions from the previous version, for the first release from the `--runtime` file), signs it and writes the
catalog entry with the changes. `apiVersion`, `publicStreams`, `vastAds`, `pages` and `settings` given in the package
manifest take precedence; the `live-tv` point forces protocol 2.

```sh
python3 tools/addons/publish.py lumaframe-addon-example-0.2.0.zip --catalog repo/v1 --key publisher.pem \
  --key-id publisher --base-url https://repo.example/v1 --cs "Novinka" --en "New feature" [--deploy ./deploy.sh]
```

The package may contain a provider logo `logo.png` or `logo.webp` in its root (raster only, at most 256 kB).

The ZIP contains `manifest.json` with the identity and version, and `lib/*.jar`. These can be directly in the root
or in a `lumaframe-addon-<id>-<version>/` folder. The runner uses the signed `mainClass` and the JAR libraries.
The add-on protocol is described by the [OpenAPI](external-addons.openapi.yaml) specification.
The optional field `"vastAds": true` in the signed manifest allows passing on the web client's ability to play
linear VAST ads. If the client announces this ability, the add-on may add `adBreaks` with a time and an ad tag URL
to the playback manifest. The tag is loaded in the browser and its domain must be listed in the signed manifest.
Provider errors may return a machine code in the `errorCode` field. The runner passes on only known codes and the
server translates them into its own messages.
When updating the server, also replace the runner file `tools/addons/runner.py` and restart the runner service.

### Add-on SDK

`tools/addons/sdk.py` helps with developing an add-on before it reaches the catalog:

```sh
python3 tools/addons/sdk.py new my-tv --name "My TV" --point live-tv   # skeleton that builds and passes its test
python3 tools/addons/sdk.py validate build/distributions/lumaframe-addon-my-tv-0.1.0.zip --runtime runtime.json
python3 tools/addons/sdk.py docs src/main/resources/manifest.json      # settings and permissions as Markdown
python3 tools/addons/sdk.py probe http://127.0.0.1:8099 --token "$TOKEN" --point live-tv
```

- `new` writes a Gradle project with the HTTP endpoint and token check, the manifest, `runtime.json` for the first
  `publish.py --runtime`, a README with the generated settings table, a test, Forgejo CI and the Gradle wrapper.
- `validate` checks the manifest (and the runtime) by the same rules and limits as the server's descriptor reader and
  prints every problem at once, so a package is not rejected only at installation. Keep its limits in sync with
  `AddonDescriptor.kt`.
- `docs` documents settings (environment variable, type, default) and permissions (domains, addresses from settings,
  `publicStreams`, server tools, library folders).
- `probe` calls a locally running add-on like the server does (health, manifest, test, categories, first channel page)
  and shows the status and response time of each call – a quick local test and performance check.

## Protocol 2: live TV and the server URL

`apiVersion: 2` extends protocol 1; a protocol 1 add-on works unchanged.

- `points` may contain `video-on-demand` and newly `live-tv` (stations, categories, stream).
- A setting of type `url` is the address of the provider's server (`http`/`https`, any port, no user name,
  password or parameters in the URL). At most two. By saving the setting, the administrator confirms it: the runner
  allows the add-on exactly this `host:port` – through CONNECT and unencrypted HTTP (a request with an absolute URL
  to the add-on proxy, one connection = one request). The declared `domains` remain only for HTTPS on port 443.
  The target must have a public IP address.
- The `live-tv` point adds the actions `/v1/categories`, `/v1/channels` (paged) and `/v1/stream`, see the
  [OpenAPI](external-addons.openapi.yaml) specification. The stream URL is fetched exclusively by the server and only
  from confirmed server addresses; the browser never gets it (it contains credentials). The server remuxes the
  `ts` (MPEG-TS), `hls` or `file` type into HLS as needed.

### The `publicStreams` permission

An IPTV playlist (M3U) takes streams and the guide from many servers the administrator does not know in advance.
An add-on with the `live-tv` point may therefore state `"publicStreams": true` in the signed package descriptor.
The server then accepts a stream URL (`/v1/stream`) and a guide URL (`/v1/guide-source`) on any **public** server:
only `http`/`https`, no user name and password in the authority, at most 2,000 characters, and all IP addresses of
the server must be public (not loopback, LAN, link-local, CGNAT, IPv6 ULA, multicast). The permission is shown in the
catalog and for the installed add-on. The add-on itself may still reach only the addresses from `url` settings
(the runner does not change).

Limitation: FFmpeg reads the HLS segment list from the stream and its segments may point elsewhere; give this
permission only to playlists you trust.

The runner receives `endpoints` in the command (a list of `host:port`, derived by the server from `url` settings).
An older runner ignores the field; a protocol 2 add-on then cannot reach the server URL.

### Internet radio

`"liveKind": "radio"` in the signed descriptor (only the `live-tv` point) marks an internet radio add-on. It uses the
same live TV actions (`/v1/categories`, `/v1/channels`, `/v1/stream`), but its stations belong to the **Radio** library,
not to live TV: live TV, its guide, recordings, checks and channel administration never see them. The server creates
the Radio library with the first enabled radio add-on (named after the server language), clients list the stations
with `GET /api/v1/radio/stations` and play one with `POST /api/v1/live/channels/{id}/play`. The library is left out
of the library list while no radio add-on is enabled. Changing `liveKind` counts as a permission change.

### Guide and streams directly from the provider

Some providers have neither a guide as an XMLTV file nor a stream at an address from the settings – they provide
both the guide and streams only through their API and CDN.

- `"liveGuide": true` in the signed descriptor (only the `live-tv` point, protocol 2): the server loads the guide with
  the `/v1/guide` action – stations in tens (`offset`, `limit`) and a time window `from`–`to` (ISO 8601). The add-on
  returns `{total, channels: [{epgId, name, programmes: [{start, stop, title, description?, subtitle?, category?,
  episode?, year?}]}]}`. A station's `epgId` must match the `epgId` from `/v1/channels`. Such a guide is stored
  together with the XMLTV guide and refreshed the same way (scheduler, manual refresh).
- `"liveDash": true` in the signed descriptor (only the `live-tv` point): when the client supports DASH, the server
  additionally sends `accept: ["dash", "hls", "ts"]` in `/v1/stream` and the add-on may return `protocol: "dash"`
  (a manifest without DRM). The server does not remux DASH – it passes the manifest and segments to the client
  through itself (the client never sees provider URLs with tokens); the player shows subtitles (including image-based
  IMSC) and track roles (audio description) directly from the manifest. `accept` is not sent to add-ons without
  `liveDash` (they may reject unknown fields in a request).
- The stream URL may also be on an **HTTPS domain from `domains`** of the signed manifest (exact match, port 443,
  no user name and password). Other domains apply as before: a confirmed server URL or `publicStreams`.
- The `/v1/stream` response may contain `userAgent` (printable ASCII, at most 200 characters). The server passes it to
  FFmpeg (`-user_agent`) for the stream and the nightly station check; without it, the FFmpeg default stays. Some CDNs
  reject the default FFmpeg User-Agent (HTTP 403).
- The `/v1/stream` response may contain `"variant": "highest"` (only `protocol: hls`): the server downloads the HLS
  master playlist and gives FFmpeg the variant with the highest bitrate up to 1080 lines. Without it, FFmpeg takes the
  first variant – the lowest quality for adaptive streams. On an error or a non-public variant address, the original
  URL stays.
