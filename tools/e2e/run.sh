#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Ondřej Klučka
# Browser tests against a running server: Google Chrome (Widevine, H.264/AAC) under Xvfb in a container.
# Usage: LUMAFRAME_E2E_PASSWORD=… [LUMAFRAME_E2E_PIN=…] tools/e2e/run.sh [http://localhost:8095]
# The admin account password is passed to the container only through an environment variable (not on the command line or in the output).
set -euo pipefail
DIR=$(cd "$(dirname "$0")" && pwd)
export BASE=${1:-http://localhost:8095}
export PW=${LUMAFRAME_E2E_PASSWORD:?Set LUMAFRAME_E2E_PASSWORD}
export PIN=${LUMAFRAME_E2E_PIN:-} # main profile PIN, if the account has profiles
TAG="lumaframe-e2e:$(cat "$DIR/Dockerfile" "$DIR/package.json" | sha256sum | cut -c1-12)"
docker image inspect "$TAG" >/dev/null 2>&1 || docker build -q -t "$TAG" "$DIR" >/dev/null
CACHE=${LUMAFRAME_E2E_CACHE:-$HOME/.cache/lumaframe-e2e}
mkdir -p "$CACHE"
cp "$DIR/package.json" "$DIR/smoke.js" "$CACHE/"
exec docker run --rm --shm-size=1g --user "$(id -u):$(id -g)" -e HOME=/tmp -e BASE -e PW -e PIN -v "$CACHE:/w" -w /w "$TAG" \
  sh -c 'test -d node_modules/playwright-core || npm install --silent --no-audit --no-fund >/dev/null 2>&1; exec timeout 420 xvfb-run -a node smoke.js'
