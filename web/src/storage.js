// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
// localStorage without crashing: blocked storage (private window, disabled cookies) returns null and writes are silently skipped.
export function readStored(key) {
  try {
    return localStorage.getItem(key)
  } catch {
    return null
  }
}

export function writeStored(key, value) {
  try {
    localStorage.setItem(key, value)
  } catch {
    // storage unavailable or full – the setting applies only until the page closes
  }
}
