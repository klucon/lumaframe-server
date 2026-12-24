// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
// API client: no duplicate keys (a later key silently overwrites an earlier one – that is how folder selection broke
// in the setup wizard) and the wizard calls the setup endpoints.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(new URL('../src/api.js', import.meta.url), 'utf8')

/** Keys of the object `export const <name> = {…}` at the first level (nested objects separately too). */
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

test('API client has no duplicate keys', () => {
  assert.deepEqual(duplicateKeys(source), [])
})

test('the setup wizard uses setup endpoints for libraries and folders', async () => {
  const calls = []
  globalThis.document = { cookie: '' }
  globalThis.fetch = async (url) => {
    calls.push(String(url))
    return new Response('{"folders":[]}', { status: 200, headers: { 'Content-Type': 'application/json' } })
  }
  const { api } = await import('../src/api.js')
  await api.setupFolders(null)
  await api.setupLibraries()
  assert.ok(calls[0].endsWith('api/v1/setup/folders'), calls[0])
  assert.ok(calls[1].endsWith('api/v1/setup/libraries'), calls[1])
})
