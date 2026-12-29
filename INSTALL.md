# Installing Lumaframe Server

A quick start for a home server with Linux and Docker. In about 15 minutes the server runs with its web interface
at `http://<server IP>:8095`. The detailed guide, including Synology, Windows, Unraid and Proxmox, is in
[docs.klucon.cz](https://docs.klucon.cz/lumaframe-server/). Configuration and volume details:
[docs/deployment/DEPLOYMENT.md](docs/deployment/DEPLOYMENT.md).

The server is published as a ready-made image `ghcr.io/klucon/lumaframe-server` for `linux/amd64` and
`linux/arm64`; nothing has to be built. (Building from source is described at the end.)

## What you need

- Linux on x86-64 or ARM64 (Debian 12/13, Ubuntu 24.04 or newer, Raspberry Pi OS 64-bit on a Raspberry Pi 4/5)
- Docker Engine 24+ with the Compose plugin (`docker compose version`)
- Media in folders the user with UID/GID `1000` may write to (can be changed, see step 2)
- Optional: Intel or AMD graphics (`/dev/dri`) for hardware transcoding

## 1. Installation folder

The server and the database need three data folders and the `compose.yaml` file:

```bash
mkdir -p ~/lumaframe/{config,cache,postgres}
cd ~/lumaframe
curl -fsSLO https://raw.githubusercontent.com/klucon/lumaframe-server/main/deploy/compose.yaml
```

Write the database password into a `.env` file next to `compose.yaml` (used only by this server, you never type it in):

```bash
echo "DB_PASSWORD=$(openssl rand -hex 24)" > .env
chmod 600 .env
```

## 2. Edit `compose.yaml`

Open `~/lumaframe/compose.yaml` and adjust:

**Version.** `image: ghcr.io/klucon/lumaframe-server:latest` always takes the newest release. If you prefer to
update to new minor versions deliberately, use a fixed tag, for example `:0.1` (bug fixes of 0.1.x only) or
`:0.1.0`.

**Media.** Mount each media folder under `/media/…`:

```yaml
      - /srv/movies:/media/movies
      - /srv/series:/media/series
      - /srv/music:/media/music
```

The folders are mounted writable: the server saves downloaded NFO files, images and subtitles into them, and the
Media manager renames files after your confirmation (with undo). The user from `user:` therefore needs write access
to the media folders. If you want a library to be read-only, mount it with `:ro` (e.g. `/srv/movies:/media/movies:ro`)
– saving into folders and the Media manager then do not work.

**Every mount needs its own path inside the container.** Two host folders cannot share one container path –
Docker refuses to start, or the second mount hides the first. Give each folder a different name, for example
when your series are on several disks (Docker Desktop on Windows):

```yaml
      - E:/Serials:/media/series-e:ro
      - I:/Serials:/media/series-i:ro
```

The names inside the container are only labels. One library can contain several folders: create a single
"Series" library in the web administration and add both `/media/series-e` and `/media/series-i` to it.

**User.** `user: "1000:1000"` is the UID:GID the server runs as. It needs write access to `config`, `cache` and the
media folders. Find yours with `id` and put it into `user:`. If you created the folders as another user (e.g. with
`sudo`), hand them over to the one from `user:`:

```bash
sudo chown -R 1000:1000 config cache      # numbers according to user:
```

Do not change the `postgres` folder – the database runs as its own user and sets the owner itself.

**Time zone.** Set `TZ` (e.g. `Europe/Berlin`) – it matters for the TV guide and scheduled tasks.

**Graphics (optional).** For transcoding with Intel/AMD graphics, uncomment the `devices` and `group_add` sections
and put the numbers of the `render` and `video` groups from your system into `group_add`:

```bash
getent group render video     # e.g. render:x:992:  video:x:44:
```

```yaml
    devices:
      - /dev/dri:/dev/dri
    group_add:
      - "992"     # render
      - "44"      # video
```

Without graphics, leave the sections commented out – transcoding then runs on the CPU.

## 3. Start

```bash
docker compose up -d
docker compose logs -f lumaframe-server
```

Docker downloads the images (the first time a few hundred MB) and starts the database and the server.

> **You cannot finish the wizard without the setup code.** It prevents someone else on the network from creating
> the administrator.

When the server is up, it prints a **setup code** for creating the administrator to the log (8 characters, an example):

```
Setup code for creating the administrator: K7MQ2XPA (also in /config/setup-code)
```

The code is also in `~/lumaframe/config/setup-code`. Leave the log with `Ctrl+C`; the server keeps running.

## 4. The wizard in your browser

Open `http://<server IP>:8095`. The wizard has seven steps:

1. **Language** – English or Czech (can be changed later).
2. **Administrator** – user name, password and the setup code from step 3.
3. **Libraries** – the type (movies, series, music, spoken word, videos…) and a folder under `/media`. Libraries can
   also be added later in Administration → Libraries.
4. **Add-ons** – information only; TMDB (descriptions and posters, needs a free API key) and MusicBrainz (album
   covers) are enabled after the installation in Administration → Add-ons. They are disabled by default and send
   nothing until you enable them.
5. **Access** – the server address in the home network and an optional public address (see below).
6. **Hardware** – the wizard shows whether it found graphics for transcoding.
7. **Summary** – after finishing, the libraries start loading.

## 5. Catalog add-ons

Live TV and video libraries are installed from the official catalog. These add-ons run separately from the server
and need the **add-on runner** on the host (Linux with systemd: Python 3, bubblewrap, Java 21). Without it, the
installation ends with the message *Connect the isolated add-on runner to the server deployment*. The runner is
shipped in the server image; copy it out with

```bash
docker compose cp lumaframe-server:/opt/lumaframe-server/addon-runner/runner.py ~/lumaframe/addon-runner.py
```

and set it up as a service following the [add-ons guide](https://docs.klucon.cz/lumaframe-server/addons.html); then uncomment
`LUMAFRAME_ADDON_DIRECTORY` and the `./addons:/addons` volume in `compose.yaml`. Technical details:
[docs/architecture/EXTERNAL-ADDONS.md](docs/architecture/EXTERNAL-ADDONS.md).

The official add-on catalog is built into the server: on **Administration → Add-ons → Catalog**, install the add-on,
enable it and fill in its settings.

## Access from the internet (optional)

Never expose the server to the internet over plain HTTP. Use a reverse proxy with HTTPS, e.g. Caddy:

```
media.example.com {
    reverse_proxy <server IP>:8095
}
```

and uncomment in `compose.yaml`:

```yaml
      LUMAFRAME_PUBLIC_URL: https://media.example.com
      LUMAFRAME_TRUSTED_PROXIES: <proxy IP as the container sees it>
```

Then run `docker compose up -d`. More in the [remote access guide](https://docs.klucon.cz/lumaframe-server/remote-access.html).

## Clients

- **Web** – directly at the server address, also on a phone.
- **Android TV** – the Lumaframe app, available for download at [klucon.cz/lumaframe-client](https://klucon.cz/lumaframe-client/).
- **Streamlet** – the module `https://repo.klucon.cz/streamlet/v1/lumaframe.json`; enter the server address, user
  name and password in its settings.

## Updates

When a new version is released, **Administration → Server status** shows it with a link to the release notes (the
server checks once a day; `LUMAFRAME_UPDATE_CHECK: "off"` turns it off). Update with:

```bash
cd ~/lumaframe
docker compose pull
docker compose up -d
```

Database migrations run automatically when the new version starts. Before that, the server backs up the database
into `~/lumaframe/config/backups` (the newest three backups are kept); if the backup fails, it stops without changing
anything. The server refuses to start an older version against a database with a newer schema – to go back, restore
the backup (see the [updates and backups guide](https://docs.klucon.cz/lumaframe-server/updates-and-backups.html)).

If you use the add-on runner, copy it again after an update and restart it:

```bash
docker compose cp lumaframe-server:/opt/lumaframe-server/addon-runner/runner.py ~/lumaframe/addon-runner.py
systemctl --user restart lumaframe-addon-runner
```

The server never updates itself. If you want automatic updates, a tool such as Watchtower can run the two commands
above for you.

## Backups

Back up `~/lumaframe/config` (it contains the encryption key `secrets.key` – without it, the stored add-on passwords
are unusable) and the database:

```bash
docker exec lumaframe-server-db pg_dump -U lumaframe lumaframe | gzip > lumaframe-$(date +%F).sql.gz
```

There is no need to back up `~/lumaframe/cache`; the server can rebuild it.

## When something does not work

| Symptom | Solution |
|---|---|
| The server exits right after start | `docker compose logs lumaframe-server` – with a wrong configuration it prints all problems at once |
| The web cannot be opened from another device on the network | the port must not be mapped as `127.0.0.1:8095:8095`; allow 8095 in the firewall (ufw) |
| A library is empty | the folder must be mounted under `/media` and readable for the user from `user:` |
| NFO files / images cannot be saved or the Media manager cannot be used | the media folder is mounted `:ro` or the user from `user:` may not write into it |
| Hardware transcoding does not work | check `devices: /dev/dri` and the group numbers in `group_add` |
| Forgotten setup code | `cat ~/lumaframe/config/setup-code` |
| Forgotten password (even of the only administrator) | `docker exec lumaframe-server /opt/lumaframe-server/bin/lumaframe-server reset-password <user>` – prints a new password, enables a disabled account and clears a temporary lock after failed attempts |

More in the [troubleshooting guide](https://docs.klucon.cz/lumaframe-server/troubleshooting.html).

## Building from source (optional)

Instead of the released image you can build your own (5–10 minutes the first time, needs Git):

```bash
sudo git clone https://github.com/klucon/lumaframe-server.git /opt/lumaframe-server
```

In `compose.yaml` replace the `image:` line of `lumaframe-server` with

```yaml
    image: lumaframe-server:local
    build: /opt/lumaframe-server
```

and start with `docker compose up -d --build`. Update with `cd /opt/lumaframe-server && sudo git pull`, then
`docker compose up -d --build` in `~/lumaframe`. The add-on runner is then `/opt/lumaframe-server/tools/addons/runner.py`.
