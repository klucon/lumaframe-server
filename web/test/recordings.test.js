// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka
import test from 'node:test'
import assert from 'node:assert/strict'
import { fileSize, groupRecordings, recordingIndex } from '../src/recordings.js'
import { describe } from '../src/notifications.js'
import { t } from '../src/i18n.js'

const r = (id, status, start, channelId = 1) => ({ id, status, start, channelId })

test('programme state in the guide', () => {
  const data = { allowed: true, channels: [1], recordings: [r(1, 'scheduled', '2026-12-14T20:00:00Z'), r(2, 'done', '2026-12-13T20:00:00Z')], rules: [{ channelId: 1, title: 'Zprávy' }] }
  const index = recordingIndex(data)
  assert.equal(index.can(1), true)
  assert.equal(index.can(2), false)
  assert.equal(index.recorded(1, { start: '2026-12-14T20:00:00.000Z' }), true)
  assert.equal(index.recorded(1, { start: '2026-12-13T20:00:00Z' }), false, 'a finished recording is no longer running')
  assert.equal(index.repeated(1, { title: 'Zprávy' }), true)
  assert.equal(index.repeated(1, { title: 'Zprávy plus' }), false)
  assert.equal(recordingIndex({ ...data, allowed: false }).can(1), false)
  assert.equal(recordingIndex(null).can(1), false)
})

test('splitting recordings', () => {
  const g = groupRecordings([r(1, 'done', '2026-12-10T20:00:00Z'), r(2, 'failed', '2026-12-12T20:00:00Z'), r(3, 'scheduled', '2026-12-15T20:00:00Z'), r(4, 'scheduled', '2026-12-14T20:00:00Z'), r(5, 'recording', '2026-12-13T20:00:00Z')])
  assert.deepEqual([g.running, g.planned, g.finished].map((l) => l.map((x) => x.id)), [[5], [4, 3], [2, 1]])
})

test('file size', () => {
  assert.equal(fileSize(21_255_728, 'cs-CZ'), '21 MB')
  assert.equal(fileSize(4_360_000_000, 'cs-CZ'), '4,4 GB')
})

test('recording notifications', () => {
  for (const lang of ['cs', 'en']) {
    const tx = t(lang)
    assert.ok(describe(tx, { kind: 'recorded', subject: 'Film', detail: 'ČT1' }).text.includes('ČT1'))
    for (const code of ['missed', 'no-folder', 'no-signal', 'disk-full', 'save-failed', 'incomplete']) {
      assert.equal(describe(tx, { kind: 'recording-failed', subject: 'Film', detail: code }).text, tx.recordings.errors[code])
      assert.ok(tx.recordings.errors[code])
    }
  }
})
