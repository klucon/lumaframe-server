// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { imageSrc, uniqueSources, vodGroups } from '../src/vod.js'

const local = { id: 1, kind: 'series', title: 'Extraktoři', year: 2023 }
const vod = { id: 'remote', kind: 'show', title: 'Extraktori', year: 2023, addon: { id: 'oneplay' }, providerId: 'show.9486' }

// The server does the merging and shuffling (VodMixTest); the web only composes links and badges.
test('a merged title links to the library detail with every platform source and copy', () => {
  const [result] = vodGroups([{ kind: 'series', local: [local, { ...local, id: 2 }], sources: [vod] }])
  assert.equal(result.href, '#/item/1?vod=oneplay%3Aremote%3Ashow.9486&copy=2')
  assert.equal(result.key, 'local:1')
  assert.deepEqual(result.sources, [vod])
})

test('a platform-only title links to the platform detail with the other sources', () => {
  const other = { ...vod, id: 'x', addon: { id: 'primaplus' }, providerId: undefined }
  const [result] = vodGroups([{ kind: 'series', local: [], sources: [vod, other] }])
  assert.equal(result.kind, 'series')
  assert.equal(result.key, 'oneplay:remote')
  assert.equal(result.href, '#/vod/title/oneplay/remote?providerId=show.9486&vod=primaplus%3Ax')
})

test('preserves complete upstream artwork URLs', () => {
  assert.equal(imageSrc('https://example.com/img?token=foo', 160), 'https://example.com/img?token=foo')
  assert.equal(imageSrc('/api/v1/image', 160), '/api/v1/image?width=160')
})

test('marks a provider locked only when none of its sources is playable', async () => {
  const { providerMarks } = await import('../src/vod.js')
  const pp = { id: 'primaplus', name: 'Prima+' }
  const op = { id: 'oneplay', name: 'Oneplay' }
  const marks = providerMarks([{ addon: pp, locked: true, requiredPlan: 'Premium' }, { addon: op }])
  assert.deepEqual(marks.map((m) => [m.id, m.locked, m.plan]), [['primaplus', true, 'Premium'], ['oneplay', false, null]])
  assert.equal(providerMarks([{ addon: pp, locked: true }, { addon: pp }])[0].locked, false)
})

test('a title returned twice by the provider is one source', () => {
  assert.deepEqual(uniqueSources([vod, { ...vod }, { ...vod, id: 'other' }]).map((s) => s.id), ['remote', 'other'])
})

test('multi-language audio has a name instead of the mul code', async () => {
  const { langName } = await import('../src/shakaTracks.js')
  assert.equal(langName('mul', 'cs'), 'Více jazyků')
  assert.equal(langName('mul', 'en'), 'Multiple languages')
  assert.equal(langName('und', 'cs'), '')
})
