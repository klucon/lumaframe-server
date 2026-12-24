# Deploying Lumaframe Server

The step-by-step installation guide is in [docs.klucon.cz](https://docs.klucon.cz/lumaframe-server/). This page is a technical reference.

## Docker Compose

The sample deployment is [`deploy/compose.yaml`](../../deploy/compose.yaml): the server built from source plus
PostgreSQL with a pinned major version. The server connects to it through `LUMAFRAME_DATABASE_URL`.
No Redis or other service is needed.

## Configuration

Environment variables take precedence over the `/config/lumaframe.properties` file (the same key names).
At start-up, the server validates all values; on an error it prints **all** problems at once and exits with code 2.

| Variable | Default | Meaning |
|---|---|---|
| `LUMAFRAME_DATABASE_URL` | – (required) | `postgresql://user:password@host:port/database` |
| `LUMAFRAME_PORT` | `8095` | HTTP port inside the container (1–65535) |
| `LUMAFRAME_CONFIG_DIR` | `/config` | settings, secret key, server identity; must exist and be writable |
| `LUMAFRAME_CACHE_DIR` | `/cache` | thumbnails, transcodes; must exist and be writable |
| `LUMAFRAME_LOG_LEVEL` | `INFO` | `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR` |
| `LUMAFRAME_BIND_ADDRESS` | `0.0.0.0` | the address the server listens on; by default all IPv4 interfaces, `::` for IPv6 |
| `LUMAFRAME_PUBLIC_URL` | – | the public URL for access from the internet, e.g. `https://media.example.com` |
| `LUMAFRAME_TRUSTED_PROXIES` | – | reverse proxies (IP or CIDR, comma-separated) whose `X-Forwarded-For` is accepted |
| `LUMAFRAME_DISCOVERY` | `on` | announcing the server in the local network (mDNS, `_lumaframe._tcp`), `off` disables it; see [discovery](#finding-the-server-in-the-network) |
| `LUMAFRAME_FFMPEG`, `LUMAFRAME_FFPROBE` | from the image | paths to FFmpeg and ffprobe |
| `LUMAFRAME_ADDON_DIRECTORY` | – | the add-on runner directory, see [isolated add-ons](../architecture/EXTERNAL-ADDONS.md) |
| `LUMAFRAME_BACKUP_BEFORE_MIGRATION` | `on` | a database backup (pg_dump) into `/config/backups` before a new version migrates the schema |
| `LUMAFRAME_PG_DUMP` | `pg_dump` | the pg_dump program for that backup (the PostgreSQL client is in the image) |
| `LUMAFRAME_UPDATE_CHECK` | `on` | a daily check for a new release on GitHub, shown in Administration → Server status; `off` disables it |

On the first start, these files are created in `/config`:

| File | Permissions | Contents |
|---|---|---|
| `secrets.key` | 600 | AES-256 key for encrypting stored secrets; **losing it = losing the stored API keys**, back it up |
| `server-identity.key` | 600 | the Ed25519 private key of the server identity |
| `server-identity.pub` | 644 | the public key; its fingerprint is `serverId` in `/api/v1/system/info` |

The server never overwrites existing keys. Passwords in URLs, tokens and API keys are masked in the log (`***`).

## Volumes

| Volume | Contents | Back up |
|---|---|---|
| `/config` | settings, the secret encryption key, Media manager backups | **yes** |
| PostgreSQL data | the database | **yes** (`pg_dump`) |
| `/cache` | transcodes, image thumbnails, previews | no (can be rebuilt) |
| `/media/*` | media and the files next to them (NFO, images, subtitles) | as you see fit |

The server stores downloaded NFO files, images and subtitles in `/media`. Renaming and rewriting existing files is
done only by the Media manager after a plan is confirmed, with a backup in `/config`. A library can also be mounted
read-only – the Media manager then does not offer writing.

### Inbox folder

A movie, series or mixed library can have an **inbox** folder (Administration → Libraries → Edit). The server scans it
like the other folders, so new files appear in the client right away and can be identified (also manually by ID).
The scheduled **Inbox** task (every 10 minutes) then proposes the identified titles in the Media manager → Proposals,
to be filed into the library by the naming template:

- a title already in the library (the same TMDB ID) goes into its folder (an episode into the season folder),
- a title in its own inbox folder is renamed there and moved as a whole (including images and NFO),
- a loose file in the inbox root gets a new folder in the first library root.

Nothing is moved without accepting a proposal; applying it can be reverted. The inbox must not overlap any library
folder, the server must be allowed to write into it, and it must be on the **same disk (volume)** as the library –
filing only renames, nothing is copied. In Docker, therefore, mount the inbox as a subfolder of the same volume, e.g.
`/media/movies` and `/media/inbox-movies` from one disk as a single `/media` volume.

## Upgrades and backups

- Releases are published as the image `ghcr.io/klucon/lumaframe-server` (`linux/amd64`, `linux/arm64`) with the tags
  `X.Y.Z`, `X.Y` and `latest`. Update: `docker compose pull && docker compose up -d`.
- Database migrations run when a new version starts. Before that, the server backs the database up with pg_dump into
  `/config/backups/lumaframe-before-<version>-<time>.dump` (the newest three are kept). If the backup fails, the
  server stops without changing anything.
- The server refuses to start an older version against a newer schema and explains how to restore from a backup.
- The update check (once a day, one anonymous request to the GitHub releases API) shows a newer version in
  Administration → Server status. The server never updates itself.

## Access from the LAN and the internet

**LAN:** the server listens on all interfaces. From the home network it is reachable at `http://<server IP>:8095`
(in Docker according to the port mapping, e.g. `"8095:8095"`). A `127.0.0.1:8095:8095` mapping would hide the server
from the LAN. If the host firewall is active (e.g. ufw), it must allow the port for the LAN.

**Internet:** always through a reverse proxy with TLS, never plain HTTP. An example for Caddy:

```
media.example.com {
    reverse_proxy lumaframe-server:8095
}
```

and in the server settings:

```
LUMAFRAME_PUBLIC_URL=https://media.example.com
LUMAFRAME_TRUSTED_PROXIES=172.16.0.0/12   # the network Caddy connects from (Docker bridge)
```

Without `LUMAFRAME_TRUSTED_PROXIES`, the server ignores the `X-Forwarded-For` header (the IP cannot be spoofed),
but behind a proxy all visitors would look like a single address (the sign-in attempt limit would block everyone).
A VPN (WireGuard, Tailscale) is an alternative to exposing the server. See also
[remote access](https://docs.klucon.cz/lumaframe-server/remote-access.html).

## Finding the server in the network

Apps (the first-run wizard on the TV) find the server in the local network without typing an address: the server
announces itself as the DNS-SD service `_lumaframe._tcp` (mDNS). The TXT record contains `id` (the server identity
fingerprint), `version`, `path` and `api` (`/api/v1/system/info`); the client always verifies the server by calling
`/api/v1/system/info`.

- **Without Docker or with `network_mode: host`**, the server announces itself (default `LUMAFRAME_DISCOVERY=on`).
- **Docker with a bridge network** (the default compose): multicast does not get from the container into the network.
  On a host with Avahi, copy [`deploy/avahi/lumaframe.service`](../../deploy/avahi/lumaframe.service) into
  `/etc/avahi/services/` and set the port under which the server is reachable from the LAN. Check with
  `avahi-browse -rt _lumaframe._tcp`.
