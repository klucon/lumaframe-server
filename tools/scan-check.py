#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Ondřej Klučka
"""Scan acceptance measurement against a running instance whose wizard has not been finished.

Usage: tools/scan-check.py BASE_URL CONFIG_DIR PERF_MEDIA
Goes through the wizard, scans the reference and the large library (tools/sample-library.py --scale …) and measures the
initial scan, catalog response times when idle and during the scan, the appearance of an added and a removed movie
(change watching) and the agreement of 300 random movies with their NFO. Temporarily adds and removes the folder
"Zbrusu nový (2026)" in PERF_MEDIA.
"""
import http.cookiejar, json, os, random, re, statistics, sys, time, urllib.request, xml.etree.ElementTree as ET
from pathlib import Path
base, cfg, media = sys.argv[1], Path(sys.argv[2]), Path(sys.argv[3])
op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar())); csrf = None
def call(m, p, b=None):
    h = {'Content-Type': 'application/json'}
    if csrf: h['X-CSRF-Token'] = csrf
    with op.open(urllib.request.Request(base + p, data=json.dumps(b).encode() if b is not None else None, headers=h, method=m), timeout=60) as r: return r.read()
def wait_scans(limit=900):
    t = time.time()
    while time.time() - t < limit:
        libs = json.loads(call('GET', '/api/v1/libraries'))
        if all(l['scan'] and l['scan']['state'] in ('done', 'failed') for l in libs): return libs, time.time() - t
        time.sleep(0.3)
    raise SystemExit('the scan did not finish')
s = json.loads(call('POST', '/api/v1/setup/admin', {'username': 'perf', 'password': 'perfheslo1', 'setupCode': (cfg / 'setup-code').read_text().strip()})); csrf = s['csrfToken']
for n, t, f in [('Filmy', 'movies', 'reference/filmy'), ('Seriály', 'shows', 'reference/serialy'), ('Velká', 'movies', 'large/filmy')]:
    call('POST', '/api/v1/setup/libraries', {'name': n, 'type': t, 'folders': [str(media / f)]})
call('POST', '/api/v1/setup/complete'); libs, initial = wait_scans()
large = next(l for l in libs if l['name'] == 'Velká'); films = next(l for l in libs if l['name'] == 'Filmy')
def p95(path, n):
    ts = []
    for _ in range(n):
        t = time.perf_counter(); call('GET', path); ts.append((time.perf_counter() - t) * 1000)
    ts.sort(); return statistics.median(ts), ts[int(len(ts) * 0.95) - 1]
idle = p95(f"/api/v1/libraries/{large['id']}/items?limit=50", 100)
call('POST', f"/api/v1/admin/libraries/{large['id']}/scan"); time.sleep(0.5)
during = p95(f"/api/v1/libraries/{large['id']}/items?limit=50", 100)
state = json.loads(call('GET', '/api/v1/libraries')); running = next(l for l in state if l['id'] == large['id'])['scan']['state']
_, rescan = wait_scans()
new = media / 'reference/filmy/Zbrusu nový (2026)'; new.mkdir(exist_ok=True); t0 = time.time(); (new / 'Zbrusu nový (2026).mkv').write_text('')
appeared = None
while time.time() - t0 < 30:
    page = json.loads(call('GET', f"/api/v1/libraries/{films['id']}/items?limit=5&sort=added"))
    if page['items'] and page['items'][0]['title'] == 'Zbrusu nový': appeared = time.time() - t0; break
    time.sleep(0.1)
(new / 'Zbrusu nový (2026).mkv').unlink(); new.rmdir(); t1 = time.time(); removed = None
while time.time() - t1 < 30:
    page = json.loads(call('GET', f"/api/v1/libraries/{films['id']}/items?limit=5&sort=added"))
    if not page['items'] or page['items'][0]['title'] != 'Zbrusu nový': removed = time.time() - t1; break
    time.sleep(0.1)
# NFO agreement: 300 random movies
items = []; cur = None
while True:
    p = json.loads(call('GET', f"/api/v1/libraries/{films['id']}/items?limit=200" + (f"&cursor={cur}" if cur else ""))); items += p['items']; cur = p['nextCursor']
    if not cur: break
random.seed(7); sample = random.sample(items, 300); mismatch = 0
for it in sample:
    d = json.loads(call('GET', f"/api/v1/items/{it['id']}")); name = d['files'][0]['name'].rsplit('.', 1)[0]
    folder = media / 'reference/filmy' / f"{it['title']} ({it['year']})"
    nfo = ET.parse(folder / f"{name}.nfo").getroot()
    if nfo.findtext('title') != it['title'] or int(nfo.findtext('year')) != it['year'] or d['ids'].get('tmdb') != nfo.find("uniqueid[@type='tmdb']").text: mismatch += 1
print(json.dumps({'initial_s': round(initial, 1), 'rescan_large_s': round(rescan, 1), 'idle_ms': [round(x) for x in idle], 'during_ms': [round(x) for x in during], 'scan_state_during': running,
                  'new_movie_s': round(appeared, 2) if appeared else None, 'removed_s': round(removed, 2) if removed else None, 'nfo_checked': len(sample), 'nfo_mismatch': mismatch, 'films': len(items)}))
