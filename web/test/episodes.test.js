// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka
import test from 'node:test'
import assert from 'node:assert/strict'
import { newestEpisodes, newestSeasons, nextUnwatched } from '../src/episodes.js'

test('seasons from the newest, specials at the end', () => {
  assert.deepEqual(newestSeasons([{ season: 1 }, { season: 0 }, { season: 3 }, { season: 2 }]).map((s) => s.season), [3, 2, 1, 0])
  assert.deepEqual(newestSeasons([{ number: 5 }, { number: 27 }], (s) => s.number).map((s) => s.number), [27, 5])
})

test('episodes from the newest, the next unwatched by broadcast order', () => {
  const eps = [{ id: 'a', episode: 1 }, { id: 'b', episode: 2 }, { id: 'c', episode: 3 }]
  assert.deepEqual(newestEpisodes(eps).map((e) => e.id), ['c', 'b', 'a'])
  assert.equal(nextUnwatched(eps, { a: { played: true } }).id, 'b')
  assert.equal(nextUnwatched(eps, { c: { played: true } }).id, 'a')
  assert.equal(nextUnwatched(eps, { a: { played: true }, b: { played: true }, c: { played: true } }), null)
})
