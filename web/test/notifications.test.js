// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { t } from '../src/i18n.js'
import { describe } from '../src/notifications.js'

test('notifications: texts by kind', () => {
  const n = { kind: 'new-episode', subject: 'Seriál', detail: 'S01E02 · Pilot', amount: 1 }
  assert.deepEqual(describe(t('cs'), n), { title: 'Seriál', text: 'Nový díl: S01E02 · Pilot' })
  assert.equal(describe(t('cs'), { ...n, detail: null, amount: 3 }).text, '3 nové díly')
  assert.equal(describe(t('en'), { kind: 'task-failed', subject: 'live-guide', detail: 'x', amount: 1 }).title, 'Task failed: Live TV guide')
  assert.equal(describe(t('cs'), { kind: 'neznamy', subject: 'x', amount: 1 }).title, null)
})

test('notifications: both languages name all kinds', () => {
  for (const tx of [t('cs'), t('en')]) {
    assert.equal(Object.keys(tx.notifications.kinds).length, 11)
    for (const kind of Object.keys(tx.notifications.kinds)) assert.ok(describe(tx, { kind, subject: 'a', detail: 'b', amount: 1 }).title, kind)
  }
})
