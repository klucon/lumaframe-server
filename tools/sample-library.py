#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Ondřej Klučka
"""Sample library for development and tests: fictional titles, short synthetic clips (ffmpeg), NFO files and images.

The naming follows the canonical form (docs/architecture/LIBRARY-TYPES.md) and adds deliberate edge cases:
4K HEVC 10-bit HDR10, several audio tracks, forced subtitles, Windows-1250 subtitles, a multi-part movie, a double
episode, a special in Season 0, a movie without metadata and a non-canonical name. No real media are used.

Usage: tools/sample-library.py [target folder]   (default: $LUMAFRAME_SERVER_DATA/sample-media)
       tools/sample-library.py --scale reference|large [target folder]   (default: $LUMAFRAME_SERVER_DATA/perf-media/<scale>)
The --scale mode creates the performance libraries as empty files with canonical names and NFO files:
reference = 3,000 movies, 300 series (10 episodes each), 50,000 tracks; large = 100,000 movies.
Existing files are skipped, so the script can be run repeatedly.
"""
import random
import os
import subprocess
import sys
from pathlib import Path

FONT = next((f for f in ["/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf", "/usr/share/fonts/dejavu/DejaVuSans-Bold.ttf"] if os.path.exists(f)), None)
SECONDS = "3"


def ff(*args, out: Path):
    if out.exists():
        return
    out.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", *args, str(out)], check=True)


def text_filter(label: str, size: int) -> str:
    if not FONT:
        return "null"
    safe = label.replace("\\", "").replace(":", "\\:").replace("'", "")
    return f"drawtext=fontfile={FONT}:text='{safe}':fontcolor=white:fontsize={size}:x=(w-tw)/2:y=(h-th)/2:box=1:boxcolor=black@0.4:boxborderw=20"


def image(out: Path, label: str, w: int, h: int, hue: int):
    """Poster/background: a colour gradient based on the title, with the title."""
    src = f"gradients=s={w}x{h}:c0=0x{hue:06x}:c1=0x0b1020:duration=1:speed=0"
    ff("-f", "lavfi", "-i", src, "-vf", text_filter(label, w // 12), "-frames:v", "1", "-q:v", "3", out=out)


def clip(out: Path, label: str, *, size="640x360", codec="h264", audio_langs=("cze",), hdr=False, audio="aac"):
    inputs = ["-f", "lavfi", "-i", f"testsrc2=s={size}:d={SECONDS}:r=24"]
    for i, _ in enumerate(audio_langs):
        inputs += ["-f", "lavfi", "-i", f"sine=frequency={440 + 220 * i}:duration={SECONDS}"]
    maps = ["-map", "0:v"] + sum((["-map", f"{i + 1}:a"] for i in range(len(audio_langs))), [])
    meta = sum(([f"-metadata:s:a:{i}", f"language={lang}"] for i, lang in enumerate(audio_langs)), [])
    if codec == "hevc10":
        venc = ["-c:v", "libx265", "-preset", "ultrafast", "-pix_fmt", "yuv420p10le", "-tag:v", "hvc1"]
        if hdr:
            venc += ["-x265-params", "log-level=error:hdr10=1:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:"
                     "master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,1):max-cll=1000,400"]
    elif codec == "mpeg4":
        venc = ["-c:v", "mpeg4", "-q:v", "5"]
    else:
        venc = ["-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p"]
    aenc = {"aac": ["-c:a", "aac", "-b:a", "96k"], "eac3": ["-c:a", "eac3", "-b:a", "192k"], "mp3": ["-c:a", "libmp3lame", "-b:a", "96k"]}[audio]
    ff(*inputs, *maps, "-vf", text_filter(label, 28) if size == "640x360" else "null", *venc, *aenc, *meta,
       "-metadata", f"title={label}", "-shortest", out=out)


SRT = "1\n00:00:00,500 --> 00:00:02,500\n{}\n"


def write(out: Path, text: str, encoding="utf-8"):
    # NFO files are rewritten (cheap, keeps the sample in line with the current generator); other files are only added
    if out.exists() and not out.name.endswith(".nfo"):
        return
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(text, encoding=encoding)


def movie_nfo(title: str, year: int, plot: str, tmdb: int) -> str:
    """NFO in the tinyMediaManager form including genres, rating and people (for the web detail page)."""
    return (f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n<movie>\n  <title>{title}</title>\n  <year>{year}</year>\n'
            f'  <plot>{plot}</plot>\n  <tagline>Ukázkový film Lumaframe</tagline>\n  <runtime>{90 + tmdb % 40}</runtime>\n'
            f'  <mpaa>12</mpaa>\n  <genre>Drama</genre>\n  <genre>Dobrodružný</genre>\n  <studio>Ukázkové studio</studio>\n'
            f'  <country>Česko</country>\n  <premiered>{year}-03-0{1 + tmdb % 9}</premiered>\n'
            f'  <ratings><rating name="imdb" max="10" default="true"><value>{6 + tmdb % 4}.{tmdb % 10}</value></rating></ratings>\n'
            f'  <uniqueid type="tmdb" default="true">{tmdb}</uniqueid>\n'
            f'  <actor><name>Jana Nováková</name><role>Kapitánka</role><order>0</order></actor>\n'
            f'  <actor><name>Petr Svoboda</name><role>Navigátor</role><order>1</order></actor>\n'
            f'  <director>Eva Dvořáková</director>\n</movie>\n')


def movie(root: Path, title: str, year: int, plot: str, tmdb: int, hue: int, *, parts=1, nfo=True, **kw):
    base = f"{title} ({year})"
    folder = root / base
    names = [base] if parts == 1 else [f"{base} part{i}" for i in range(1, parts + 1)]
    ext = ".avi" if kw.get("codec") == "mpeg4" else ".mkv"
    for n in names:
        clip(folder / (n + ext), f"{title} {n[len(base):].strip()}".strip(), **kw)
    if nfo:
        write(folder / f"{names[0]}.nfo", movie_nfo(title, year, plot, tmdb))
        write(folder / "movie.nfo", movie_nfo(title, year, plot, tmdb))
        image(folder / f"{names[0]}-poster.jpg", title, 400, 600, hue)
        image(folder / f"{names[0]}-fanart.jpg", title, 1280, 720, hue)
    return folder, names[0]


def show(root: Path, title: str, year: int, plot: str, tvdb: int, hue: int, episodes):
    folder = root / f"{title} ({year})"
    write(folder / "tvshow.nfo", f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n<tvshow>\n  <title>{title}</title>\n'
          f'  <year>{year}</year>\n  <plot>{plot}</plot>\n  <uniqueid type="tvdb" default="true">{tvdb}</uniqueid>\n</tvshow>\n')
    image(folder / "poster.jpg", title, 400, 600, hue)
    image(folder / "fanart.jpg", title, 1280, 720, hue)
    for season, code, name in episodes:
        stem = f"{title} - {code} - {name}"
        ep_dir = folder / f"Season {season}"
        clip(ep_dir / f"{stem}.mkv", f"{code} {name}")
        first = int(code.split("E")[1].split("-")[0])
        write(ep_dir / f"{stem}.nfo", f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n<episodedetails>\n  <title>{name}</title>\n'
              f'  <season>{season}</season>\n  <episode>{first}</episode>\n</episodedetails>\n')
        image(ep_dir / f"{stem}-thumb.jpg", f"{code}", 640, 360, hue)


WORDS = ["Hvězdná", "Poslední", "Tichá", "Černý", "Zlatá", "Ztracený", "Noční", "Velká", "Malý", "Studená", "Žlutý",
         "Řeka", "Cesta", "Hlídka", "Zahrada", "Bouře", "Město", "Kůň", "Šachy", "Údolí", "Ostrov", "Vlak", "Dům",
         "Night", "Last", "Silent", "Golden", "Lost", "River", "Road", "Garden", "Storm", "City", "Island", "Train"]


def title(rng: random.Random, i: int) -> str:
    return f"{rng.choice(WORDS)} {rng.choice(WORDS).lower()} {i}"


def touch(path: Path, text: str = ""):
    if path.exists():
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def empty_movies(root: Path, count: int, rng: random.Random):
    for i in range(1, count + 1):
        name, year = title(rng, i), 1950 + rng.randrange(76)
        base = f"{name} ({year})"
        touch(root / base / f"{base}.mkv")
        touch(root / base / f"{base}.nfo", movie_nfo(name, year, "", 1_000_000 + i))


def empty_shows(root: Path, count: int, episodes: int, rng: random.Random):
    for i in range(1, count + 1):
        name, year = title(rng, i), 1980 + rng.randrange(46)
        folder = root / f"{name} ({year})"
        touch(folder / "tvshow.nfo", f"<tvshow><title>{name}</title><year>{year}</year></tvshow>\n")
        for e in range(1, episodes + 1):
            stem = f"{name} - S01E{e:02d} - Díl {e}"
            touch(folder / "Season 1" / f"{stem}.mkv")
            touch(folder / "Season 1" / f"{stem}.nfo", f"<episodedetails><season>1</season><episode>{e}</episode></episodedetails>\n")


def empty_music(root: Path, songs: int, rng: random.Random):
    per_album = 12
    for a in range(songs // per_album + 1):
        artist = f"{rng.choice(WORDS)} {a // 10}"
        album = root / artist / f"{title(rng, a)} ({1960 + rng.randrange(66)})"
        for t in range(1, per_album + 1):
            if a * per_album + t > songs:
                return
            touch(album / f"{t:02d} - Skladba {t}.mp3")


def scale(kind: str, target: Path):
    rng = random.Random(42)
    if kind == "reference":
        empty_movies(target / "filmy", 3_000, rng)
        empty_shows(target / "serialy", 300, 10, rng)
        empty_music(target / "hudba", 50_000, rng)
    elif kind == "large":
        empty_movies(target / "filmy", 100_000, rng)
    else:
        sys.exit(f"Unknown size '{kind}' (reference | large)")
    print(target)


def main():
    data = os.environ.get("LUMAFRAME_SERVER_DATA")
    if len(sys.argv) > 2 and sys.argv[1] == "--scale":
        kind = sys.argv[2]
        target = Path(sys.argv[3]) if len(sys.argv) > 3 else (Path(data) / "perf-media" / kind if data else None)
        if target is None:
            sys.exit("Enter a target folder or set LUMAFRAME_SERVER_DATA")
        scale(kind, target)
        return
    target = Path(sys.argv[1]) if len(sys.argv) > 1 else (Path(data) / "sample-media" if data else None)
    if target is None:
        sys.exit("Enter a target folder or set LUMAFRAME_SERVER_DATA")
    films, shows, kids, videos = target / "filmy", target / "serialy", target / "deti", target / "videa"

    f, n = movie(films, "Hvězdná hlídka", 2024, "The crew of a patrol ship guards the edge of the system.", 900001, 0x3b2a8f,
                 audio_langs=("cze", "eng"))
    write(f / f"{n}.cs.forced.srt", SRT.format("[vynucené] Cizojazyčná pasáž"))
    write(f / f"{n}.cs.srt", SRT.format("Plné české titulky"))
    movie(films, "Poslední vlak", 2019, "4K HDR10 sample in 10-bit HEVC.", 900002, 0x8f2a4a,
          size="3840x2160", codec="hevc10", hdr=True, audio="eac3", audio_langs=("cze", "eng"))
    f, n = movie(films, "Stará kamera", 1998, "Older format: AVI, MPEG-4 and MP3.", 900003, 0x6b5a2a, codec="mpeg4", audio="mp3")
    write(f / f"{n}.cs.srt", SRT.format("Titulky ve Windows-1250: příliš žluťoučký kůň"), encoding="cp1250")
    movie(films, "Dlouhá cesta", 2021, "A multi-part movie (part1, part2).", 900004, 0x2a6b5a, parts=2)
    movie(films, "Bez metadat", 2020, "", 0, 0x444444, nfo=False)
    clip(films / "Nekanonicky.Nazev.2023.2160p.WEB.H264-Skupina.mkv", "Nekanonický název")
    # WebM for the player test: a multi-part movie (part1, part2) and a movie in two versions
    for name, files in [("Dvoudílná výprava (2022)", ["Dvoudílná výprava (2022) part1", "Dvoudílná výprava (2022) part2"]),
                        ("Dvě verze (2021)", ["Dvě verze (2021) - 1080p", "Dvě verze (2021) - 720p"])]:
        for i, base in enumerate(files):
            out = films / name / f"{base}.webm"
            if not out.exists():
                ff("-f", "lavfi", "-i", f"testsrc2=s=640x360:d=8:r=24", "-f", "lavfi", "-i", f"sine=frequency={300 + 100 * i}:duration=8",
                   "-c:v", "libvpx-vp9", "-b:v", "200k", "-deadline", "realtime", "-c:a", "libopus", "-shortest", out=out)
        write(films / name / f"{files[0]}.nfo", movie_nfo(name[:-7], int(name[-5:-1]), "A sample of versions and parts.", 900010 + len(files[0])))
    show(shows, "Rodina Novákových", 2022, "A family series about everyday life.", 800001, 0x2a5a8f, [
        (1, "S01E01", "Pilot"), (1, "S01E02-E03", "Dvojdíl"), (1, "S01E04", "Žluťoučký kůň"), (0, "S00E01", "Vánoční speciál")])
    movie(kids, "Tlapky na stopě", 2023, "A children's movie in a mixed library.", 900005, 0x8f6b2a)
    show(kids, "Kamarádi z lesa", 2020, "A children's series in a mixed library.", 800002, 0x3f8f2a, [(1, "S01E01", "Ztracený klíč")])
    clip(videos / "Výlet na hory 2025.mkv", "Výlet na hory")
    clip(videos / "Koncert ve škole.mp4", "Koncert ve škole")
    # WebM (VP9 + Opus) plays directly in every browser – tests the web player without transcoding
    webm = videos / "Západ slunce.webm"
    if not webm.exists():
        ff("-f", "lavfi", "-i", "testsrc2=s=640x360:d=20:r=24", "-f", "lavfi", "-i", "sine=frequency=330:duration=20",
           "-c:v", "libvpx-vp9", "-b:v", "300k", "-deadline", "realtime", "-c:a", "libopus", "-shortest", out=webm)
    write(videos / "Západ slunce.cs.srt", "1\n00:00:01,000 --> 00:00:06,000\nČeské titulky – žluťoučký kůň\n", encoding="cp1250")
    write(videos / "Západ slunce.cs.forced.srt", "1\n00:00:02,000 --> 00:00:08,000\n[vynucené] Cizojazyčná pasáž\n")
    print(target)


if __name__ == "__main__":
    main()
