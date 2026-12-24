#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Ondřej Klučka
"""Prints the package object for the catalog from a verified ZIP and manifest."""

import argparse
import base64
import hashlib
import json
import re
import subprocess
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("descriptor", type=Path)
parser.add_argument("package", type=Path)
parser.add_argument("private_key", type=Path)
parser.add_argument("key_id")
args = parser.parse_args()

if not re.fullmatch(r"[a-z0-9][a-z0-9-]{1,40}", args.key_id):
    parser.error("Invalid key ID")
descriptor = args.descriptor.read_bytes()
manifest = json.loads(descriptor)
with args.package.open("rb") as package:
    digest = hashlib.file_digest(package, "sha256").hexdigest()
if manifest.get("sha256") != digest:
    parser.error("The package SHA-256 does not match the manifest")

signature = subprocess.check_output([
    "openssl", "pkeyutl", "-sign", "-rawin", "-inkey", str(args.private_key),
    "-in", str(args.descriptor),
])
if len(signature) != 64:
    parser.error("Use an Ed25519 signing key")
print(json.dumps({
    "url": manifest["url"],
    "sha256": digest,
    "keyId": args.key_id,
    "descriptor": base64.b64encode(descriptor).decode(),
    "signature": base64.b64encode(signature).decode(),
}, indent=2))
