#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Ondřej Klučka
"""Publishes a new version of an isolated add-on to the catalog with a single command.

Steps: reads the manifest from the ZIP package (directory lumaframe-addon-<id>-<version>/), checks that the version is
newer than in the catalog, copies the package to extensions/<id>/<version>/, builds the descriptor (manifest fields +
runtime, settings and permissions from the previous version or from the --runtime file), signs it (sign.py), updates
the catalog entry including the changes and optionally runs the catalog deployment.

  publish.py ZIP --catalog DIR --key PEM --key-id ID --base-url URL --cs "Změna" --en "Change" [--deploy SCRIPT]
"""

import argparse
import base64
import datetime
import hashlib
import json
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

MANIFEST_FIELDS = ["id", "name", "version", "author", "license", "homepage", "icon", "description", "points", "libraryTypes", "domains"]
# Taken over from the previous version whatever the package manifest does not contain: runtime, settings and permissions.
CARRIED_FIELDS = ["apiVersion", "runtime", "settings", "pages", "vastAds", "publicStreams", "episodeOrder", "liveGuide",
                  "liveDash", "liveKind", "items", "tools", "resources"]


def version_key(version: str) -> tuple:
    # A final version is newer than a pre-release with the same number (1.0.0 > 1.0.0-beta.1).
    main, _, pre = version.partition("-")
    return (tuple(int(part) for part in re.findall(r"\d+", main)), not pre, tuple(int(part) for part in re.findall(r"\d+", pre)))


def read_manifest(package: Path) -> dict:
    with zipfile.ZipFile(package) as archive:
        names = [name for name in archive.namelist() if re.fullmatch(r"lumaframe-addon-[a-z0-9-]+-[0-9][0-9A-Za-z.+-]*/manifest\.json", name)]
        if len(names) != 1:
            sys.exit("The package must contain exactly one lumaframe-addon-<id>-<version>/manifest.json")
        manifest = json.loads(archive.read(names[0]))
    if names[0] != f"lumaframe-addon-{manifest['id']}-{manifest['version']}/manifest.json":
        sys.exit("The directory in the package does not match the ID and version from the manifest")
    return manifest


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("package", type=Path)
    parser.add_argument("--catalog", type=Path, required=True, help="catalog root (contains catalog.json)")
    parser.add_argument("--key", type=Path, required=True, help="Ed25519 private key (PEM)")
    parser.add_argument("--key-id", required=True)
    parser.add_argument("--base-url", required=True, help="public URL of the catalog root, for example https://repo.example/v1")
    parser.add_argument("--cs", action="append", required=True, help="change in Czech (repeatable)")
    parser.add_argument("--en", action="append", required=True, help="change in English (repeatable)")
    parser.add_argument("--runtime", type=Path, help="JSON with apiVersion/runtime/settings: required for the first release, overrides the inherited values in later ones")
    parser.add_argument("--date", default=datetime.date.today().isoformat())
    parser.add_argument("--deploy", type=Path, help="catalog deployment script, run after writing")
    args = parser.parse_args()

    manifest = read_manifest(args.package)
    addon, version = manifest["id"], manifest["version"]
    catalog_file = args.catalog / "catalog.json"
    catalog = json.loads(catalog_file.read_text())
    entries = catalog["extensions"] if isinstance(catalog, dict) else catalog
    entry = next((e for e in entries if e["id"] == addon), None)
    if entry and version_key(version) <= version_key(entry["version"]):
        sys.exit(f"Version {version} is not newer than {entry['version']} in the catalog")

    if args.runtime:
        # --runtime takes precedence in later releases too: a settings change (for example type url → urls)
        carried = json.loads(args.runtime.read_text())
    elif entry:
        previous = json.loads(base64.b64decode(entry["package"]["descriptor"]))
        carried = {k: previous[k] for k in CARRIED_FIELDS if k in previous}
    else:
        sys.exit("The first release of an add-on needs --runtime (apiVersion, runtime, settings)")
    # The new version decides protocol and permissions: manifest fields take precedence; live TV requires protocol 2.
    # Downloads: items, tools from the server and sandbox resources belong in the add-on manifest.
    for key in ("apiVersion", "publicStreams", "vastAds", "episodeOrder", "liveGuide", "liveDash", "liveKind", "pages", "settings", "items",
                "tools", "resources"):
        if key in manifest:
            carried[key] = manifest[key]
    if "live-tv" in manifest.get("points", []):
        carried["apiVersion"] = max(int(carried.get("apiVersion", 1)), 2)
    if "downloads" in manifest.get("points", []):
        carried["apiVersion"] = max(int(carried.get("apiVersion", 1)), 3)

    target_dir = args.catalog / "extensions" / addon / version
    target_dir.mkdir(parents=True, exist_ok=True)
    target = target_dir / args.package.name
    shutil.copyfile(args.package, target)
    digest = hashlib.sha256(target.read_bytes()).hexdigest()
    descriptor = {k: manifest[k] for k in MANIFEST_FIELDS if k in manifest}
    descriptor.update(carried)
    descriptor.update(url=f"{args.base_url}/extensions/{addon}/{version}/{target.name}", sha256=digest)
    descriptor_file = target_dir / "descriptor.json"
    descriptor_file.write_text(json.dumps(descriptor, ensure_ascii=False, separators=(",", ":")))
    signed = subprocess.run(
        [sys.executable, str(Path(__file__).with_name("sign.py")), str(descriptor_file), str(target), str(args.key), args.key_id],
        capture_output=True, text=True, check=True,
    ).stdout

    fields = {k: manifest[k] for k in MANIFEST_FIELDS if k in manifest}
    if carried.get("publicStreams"):
        fields["publicStreams"] = True
    if entry is None:
        entry = {}
        entries.append(entry)
    changelog = [c for c in (entry.get("changelog") or []) if c["version"] != version]
    entry.update(fields)
    entry["package"] = json.loads(signed)
    entry["changelog"] = [{"version": version, "date": args.date, "changes": {"cs": args.cs, "en": args.en}}] + changelog
    catalog_file.write_text(json.dumps(catalog, ensure_ascii=False, indent=2) + "\n")
    print(f"{addon} {version} published ({digest[:12]})")
    if args.deploy:
        subprocess.run([str(args.deploy)], check=True)


if __name__ == "__main__":
    main()
