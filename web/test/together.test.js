// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka
import { test } from 'node:test'
import assert from 'node:assert/strict'
// together.svelte.js uses the $state rune, which plain Node does not know – it is stubbed for the pure helpers.
globalThis.$state = (v) => v
const { syncSteps, normalizeCode, inviteLink, DRIFT_MS } = await import('../src/together.svelte.js')

test('room state turns into the steps for the local player', () => {
  const room = { itemId: 5, positionMs: 60_000, paused: false }
  assert.deepEqual(syncSteps(room, { itemId: 5, positionMs: 60_500, paused: false }), [])
  assert.deepEqual(syncSteps(room, { itemId: 5, positionMs: 60_000 + DRIFT_MS + 1, paused: true }), [{ type: 'seek', positionMs: 60_000 }, { type: 'resume' }])
  assert.deepEqual(syncSteps({ ...room, paused: true }, { itemId: 5, positionMs: 60_000, paused: false }), [{ type: 'pause' }])
  assert.deepEqual(syncSteps(room, { itemId: 6, positionMs: 0, paused: true }), [])
  assert.deepEqual(syncSteps(room, null), [])
})

test('codes typed by people and the invitation link', () => {
  assert.equal(normalizeCode(' ab-c2 3d9 '), 'ABC23D')
  assert.equal(inviteLink('ABC234', 'https://tv.example/'), 'https://tv.example/#/together/ABC234')
})
