#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Ondřej Klučka
"""Performance measurement of the Docker image against the performance budgets.

Usage (after `tools/dev-db.sh start`):
    tools/perf.py IMAGE

Starts a temporary container (host network, free port, its own lumaframe_perf database in dev-db), mounts the
performance libraries from $LUMAFRAME_SERVER_DATA/perf-media (tools/sample-library.py --scale …) read-only,
goes through the wizard via the API and measures: image size, start until /health, idle RSS and API response times.
Prints the result as a Markdown table. Cleans up the container and the database afterwards.
"""
import http.cookiejar
import json
import os
import socket
import statistics
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

NAME = "lumaframe-server-perf"
DB = "lumaframe_perf"


def sh(*args, check=True):
    return subprocess.run(args, check=check, capture_output=True, text=True).stdout.strip()


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Client:
    def __init__(self, base):
        self.base = base
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        self.csrf = None

    def call(self, method, path, body=None):
        headers = {"Content-Type": "application/json"}
        if self.csrf:
            headers["X-CSRF-Token"] = self.csrf
        req = urllib.request.Request(self.base + path, data=json.dumps(body).encode() if body is not None else None,
                                     headers=headers, method=method)
        with self.opener.open(req, timeout=60) as r:
            data = r.read()
        return data

    def timed(self, path, rounds):
        times, size = [], 0
        for _ in range(rounds):
            t = time.perf_counter()
            size = len(self.call("GET", path))
            times.append((time.perf_counter() - t) * 1000)
        times.sort()
        return statistics.median(times), times[max(0, int(len(times) * 0.95) - 1)], size


def rss_mb(container):
    """RSS of the Java process in the container (sum over the process and its children)."""
    pid = sh("docker", "inspect", "-f", "{{.State.Pid}}", container)
    pids = [pid]
    total = 0
    while pids:
        p = pids.pop()
        try:
            status = Path(f"/proc/{p}/status").read_text()
            total += next(int(line.split()[1]) for line in status.splitlines() if line.startswith("VmRSS"))
            for task in Path(f"/proc/{p}/task").iterdir():
                pids += (task / "children").read_text().split()
        except (OSError, StopIteration):
            pass
    return total / 1024


def main():
    image = sys.argv[1] if len(sys.argv) > 1 else sys.exit(__doc__)
    data = Path(os.environ["LUMAFRAME_SERVER_DATA"])
    media = data / "perf-media"
    if not (media / "large" / "filmy").is_dir():
        sys.exit("Performance libraries missing: tools/sample-library.py --scale reference && … --scale large")
    db_url = sh(str(Path(__file__).parent / "dev-db.sh"), "url", "dev").rsplit("/", 1)[0] + "/" + DB
    sh("docker", "exec", "lumaframe-server-dev-db", "dropdb", "-U", "lumaframe", "--if-exists", DB)
    sh("docker", "exec", "lumaframe-server-dev-db", "createdb", "-U", "lumaframe", DB)
    port = free_port()
    work = Path(tempfile.mkdtemp(prefix="perf-", dir=data / "temporary"))
    (work / "config").mkdir()
    (work / "cache").mkdir()
    size_mb = int(sh("docker", "image", "inspect", "-f", "{{.Size}}", image)) / 1e6
    started = time.perf_counter()
    java_opts = os.environ.get("PERF_JAVA_OPTS")  # compare JVM settings without rebuilding the image
    extra = ["-e", f"JAVA_OPTS={java_opts}"] if java_opts else []
    sh("docker", "run", "-d", "--rm", "--name", NAME, "--network", "host", "--user", f"{os.getuid()}:{os.getgid()}", *extra,
       "-e", f"LUMAFRAME_PORT={port}", "-e", f"LUMAFRAME_DATABASE_URL={db_url}", "-e", "LUMAFRAME_BIND_ADDRESS=127.0.0.1",
       "-v", f"{work / 'config'}:/config", "-v", f"{work / 'cache'}:/cache", "-v", f"{media}:/media/perf:ro", image)
    base = f"http://127.0.0.1:{port}"
    try:
        for _ in range(600):
            try:
                if urllib.request.urlopen(base + "/health", timeout=1).read() == b"OK":
                    break
            except OSError:
                time.sleep(0.05)
        start_s = time.perf_counter() - started
        c = Client(base)
        code = (work / "config" / "setup-code").read_text().strip()
        session = json.loads(c.call("POST", "/api/v1/setup/admin",
                                    {"username": "perf", "password": "perfheslo1", "setupCode": code}))
        c.csrf = session["csrfToken"]
        for name, kind, folder in [("Filmy", "movies", "reference/filmy"), ("Seriály", "shows", "reference/serialy"),
                                   ("Hudba", "music", "reference/hudba"), ("Velká", "movies", "large/filmy")]:
            c.call("POST", "/api/v1/setup/libraries", {"name": name, "type": kind, "folders": ["/media/perf/" + folder]})
        c.call("POST", "/api/v1/setup/complete")  # finishing the wizard starts the initial scan of all libraries
        scan_started = time.perf_counter()
        libraries = []
        while time.perf_counter() - scan_started < 900:
            libraries = json.loads(c.call("GET", "/api/v1/libraries"))
            if all(l["scan"] and l["scan"]["state"] in ("done", "failed") for l in libraries):
                break
            time.sleep(0.5)
        scan_s = time.perf_counter() - scan_started
        scanned_ok = all(l["scan"]["state"] == "done" for l in libraries)
        items = sum(sum(l["counts"].values()) - l["counts"]["unidentified"] for l in libraries)
        time.sleep(30)
        idle = rss_mb(NAME)
        rows = [
            ("Image size", f"{size_mb:.0f} MB", "< 1000 MB", size_mb < 1000),
            ("Start until /health", f"{start_s:.1f} s", "< 10 s", start_s < 10),
            (f"Initial scan of 4 libraries (312,000 files, {items:,} items; without ffprobe)".replace(",", " "),
             f"{scan_s:.0f} s", "< 10 min", scanned_ok and scan_s < 600),
            ("Idle RSS after the scan", f"{idle:.0f} MB", "< 400 MB", idle < 400),
        ]
        for label, path, rounds, budget in [
            ("GET /api/v1/libraries", "/api/v1/libraries", 200, 150),
            ("GET /api/v1/admin/overview", "/api/v1/admin/overview", 50, 150),
            ("Listing a folder with 3,000 movies", "/api/v1/admin/folders?path=/media/perf/reference/filmy", 20, 150),
            # Folder selection is a rare administrator action; budget: listing up to 100,000 subfolders.
            ("Listing a folder with 100,000 movies", "/api/v1/admin/folders?path=/media/perf/large/filmy", 10, 500),
        ]:
            p50, p95, size = c.timed(path, rounds)
            rows.append((f"{label} (p50 / p95, {size / 1024:.0f} kB)", f"{p50:.0f} / {p95:.0f} ms", f"p95 < {budget} ms", p95 < budget))
        large = next(l["id"] for l in libraries if l["name"] == "Velká")
        p50, p95, _ = c.timed(f"/api/v1/libraries/{large}/items?limit=50", 50)
        rows.append(("Catalog: first page of 50 movies out of 100,000 (p50 / p95)", f"{p50:.0f} / {p95:.0f} ms", "p95 < 150 ms", p95 < 150))
        cursor = None
        for _ in range(500):  # 25,000 entries deep
            page = json.loads(c.call("GET", f"/api/v1/libraries/{large}/items?limit=50" + (f"&cursor={cursor}" if cursor else "")))
            cursor = page["nextCursor"]
        p50, p95, _ = c.timed(f"/api/v1/libraries/{large}/items?limit=50&cursor={cursor}", 50)
        rows.append(("Catalog: page of 50 movies after 25,000 items (p50 / p95)", f"{p50:.0f} / {p95:.0f} ms", "p95 < 150 ms", p95 < 150))
        p50, p95, _ = c.timed(f"/api/v1/libraries/{large}/items?limit=50&sort=added", 50)
        rows.append(("Catalog: recently added, 50 items (p50 / p95)", f"{p50:.0f} / {p95:.0f} ms", "p95 < 150 ms", p95 < 150))
        peak = rss_mb(NAME)
        time.sleep(60)
        after = rss_mb(NAME)
        rows.append(("RSS right after load", f"{peak:.0f} MB", "—", True))
        rows.append(("RSS 60 s after load (back to idle)", f"{after:.0f} MB", "< 400 MB", after < 400))
    finally:
        sh("docker", "stop", "-t", "10", NAME, check=False)
        sh("docker", "exec", "lumaframe-server-dev-db", "dropdb", "-U", "lumaframe", "--if-exists", DB, check=False)
    print(f"Image `{image}`, {time.strftime('%Y-%m-%d %H:%M')}, {os.cpu_count()} CPU, JAVA_OPTS: {java_opts or 'image default'}\n")
    print("| Metric | Measured | Budget | |\n|---|---|---|---|")
    for label, value, budget, ok in rows:
        print(f"| {label} | {value} | {budget} | {'✅' if ok else '❌'} |")
    print(f"\nWorking folder (configuration, cache): {work}")


if __name__ == "__main__":
    main()
