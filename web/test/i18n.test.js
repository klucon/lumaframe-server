// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
// Texts: no duplicate keys – a later key silently overwrites an earlier one (the "Permissions" heading overwritten
// by an object of permission names was shown as [object Object]).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { t, plural } from '../src/i18n.js'

const source = readFileSync(new URL('../src/i18n.js', import.meta.url), 'utf8')

function duplicateKeys(text) {
  const found = []
  const stack = [new Set()]
  const keyPattern = /^\s*([A-Za-z_$][\w$]*)\s*:/
  for (const line of text.split('\n')) {
    const match = line.match(keyPattern)
    if (match && stack.length > 1) {
      const scope = stack[stack.length - 1]
      if (scope.has(match[1])) found.push(match[1])
      scope.add(match[1])
    }
    for (const char of line.replace(/'[^']*'|"[^"]*"|`[^`]*`/g, '')) {
      if (char === '{') stack.push(new Set())
      else if (char === '}' && stack.length > 1) stack.pop()
    }
  }
  return found
}

test('texts have no duplicate keys', () => {
  assert.deepEqual(duplicateKeys(source), [])
})

test('add-on permissions heading is text in both languages', () => {
  for (const language of ['cs', 'en']) {
    const tx = t(language).extensions
    assert.equal(typeof tx.permissions, 'string', language)
    assert.equal(typeof tx.permissionNames.folders, 'string', language)
  }
})

// Czech and English have the same keys – a missing translation would show undefined in that language.
function keyPaths(value, prefix = '') {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) return [prefix]
  return Object.keys(value).flatMap((key) => keyPaths(value[key], prefix ? `${prefix}.${key}` : key))
}

// An exception: `jobs` is a dictionary of TMDB job name translations; English shows the original name.
test('cs and en have the same keys', () => {
  const own = (k) => !k.startsWith('jobs.')
  const cs = new Set(keyPaths(t('cs')).filter(own))
  const en = new Set(keyPaths(t('en')).filter(own))
  assert.deepEqual([...cs].filter((k) => !en.has(k)), [], 'missing in en')
  assert.deepEqual([...en].filter((k) => !cs.has(k)), [], 'missing in cs')
})

// Every text code the server sends (EventText.of("code", …)) has a template in each language.
test('event codes of the server have templates', async () => {
  const { readdirSync, statSync } = await import('node:fs')
  const { join } = await import('node:path')
  const root = new URL('../..', import.meta.url).pathname
  const codes = new Set()
  const walk = (dir) => {
    for (const name of readdirSync(dir)) {
      const path = join(dir, name)
      if (statSync(path).isDirectory()) walk(path)
      else if (name.endsWith('.kt')) for (const m of readFileSync(path, 'utf8').matchAll(/EventText\.of\(\s*"([^"]+)"/g)) codes.add(m[1])
    }
  }
  for (const module of readdirSync(root).filter((n) => n.startsWith('server-'))) {
    const main = join(root, module, 'src', 'main')
    try { walk(main) } catch { /* a module without sources */ }
  }
  // Codes built at runtime: the add-on call area.
  for (const area of ['live', 'downloads', 'vod']) codes.add(`addon.call.${area}`)
  codes.delete('addon.call.${area(action)}')
  assert.ok(codes.size > 30, `found ${codes.size} codes`)
  for (const language of ['cs', 'en']) {
    const missing = [...codes].filter((code) => !t(language).events[code])
    assert.deepEqual(missing, [], `${language}: missing event templates`)
  }
  assert.deepEqual(Object.keys(t('cs').events).sort(), Object.keys(t('en').events).sort())
})

test('eventText uses the template, falls back to the message and puts the subject first', async () => {
  const { eventText } = await import('../src/i18n.js')
  const cs = t('cs')
  assert.equal(eventText(cs, { code: 'scan.finished', params: { files: '10', new: '2', removed: '0' }, message: 'x', subject: 'Filmy' }),
    'Filmy: sken dokončen, soubory 10, nové 2, odebrané 0')
  assert.equal(eventText(cs, { code: 'unknown.code', params: {}, message: 'Fallback text' }), 'Fallback text')
  assert.equal(eventText(cs, { code: null, params: {}, message: 'Free text from an add-on', subject: 'iptv' }), 'iptv: Free text from an add-on')
})

test('counts use plural forms in both languages', () => {
  const en = t('en')
  const cs = t('cs')
  assert.equal(plural(en.live.channelCount, 1, 'en-GB'), '1 channel')
  assert.equal(plural(en.live.channelCount, 2, 'en-GB'), '2 channels')
  assert.equal(plural(cs.live.channelCount, 1), '1 stanice')
  assert.equal(plural(cs.live.channelCount, 5), '5 stanic')
  assert.equal(plural(cs.live.guideLoaded, 3), 'Načteny 3 pořady')
  assert.equal(plural('{n} min', 1500, 'en-GB'), '1,500 min', 'a plain string only gets the number')
})
