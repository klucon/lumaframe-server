// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
// A new server version while the web is open: when moving to another page (at most once a minute) the server version
// is compared with the version the web loaded with; when they differ, the web reloads (not during playback).

let loaded = null
let checkedAt = 0
const INTERVAL = 60_000

const fetchVersion = () => fetch('api/v1/system/info', { cache: 'no-store' }).then((r) => r.json()).then((i) => i.version)

fetchVersion().then((v) => (loaded = v), () => {})

/** The version the web loaded with; null = not known yet. */
export const runningVersion = () => loaded

export async function reloadIfUpdated(playing = false) {
  if (playing || !loaded || Date.now() - checkedAt < INTERVAL) return
  checkedAt = Date.now()
  try {
    const version = await fetchVersion()
    if (version && version !== loaded) location.reload()
  } catch {
    /* the server is unavailable – tried at the next page change */
  }
}
