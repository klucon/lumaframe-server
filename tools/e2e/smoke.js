// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
// Short browser tests after deployment: sign-in, playback from a library, search with sources,
// iVysílání VOD (no DRM), live TV, live TV administration. Watch positions are not saved; sign out at the end.
// Ad-supported VOD (Prima+) is deliberately not tested – every run would create fake ad impressions.
const { chromium } = require('playwright-core')

const BASE = process.env.BASE || 'http://localhost:8095'
const results = []
const check = async (name, fn) => {
  const started = Date.now()
  try {
    const detail = await fn()
    results.push({ name, ok: true, ms: Date.now() - started, detail })
  } catch (e) {
    results.push({ name, ok: false, ms: Date.now() - started, detail: String(e.message || e).split('\n')[0].slice(0, 200) })
  }
}

async function playing(page, seconds = 2, timeout = 45000) {
  await page.waitForFunction((s) => [...document.querySelectorAll('video')].some((v) => v.videoWidth > 0 && v.currentTime > s), seconds, { timeout })
  return page.evaluate(() => [...document.querySelectorAll('video')].map((v) => `${v.videoWidth}px t=${v.currentTime.toFixed(1)}`).join(', '))
}

;(async () => {
  const browser = await chromium.launch({
    executablePath: '/usr/bin/google-chrome',
    headless: false,
    args: ['--no-sandbox', '--disable-dev-shm-usage', '--autoplay-policy=no-user-gesture-required'],
  })
  const page = await browser.newPage({ viewport: { width: 1400, height: 900 }, timezoneId: 'Europe/Prague' })
  const errors = []
  page.on('pageerror', (e) => errors.push(String(e).slice(0, 200)))
  await page.route('**/progress', (r) => r.fulfill({ status: 204 }))
  const api = (path) => page.evaluate(async (p) => (await fetch(p)).json(), path)

  await check('sign-in', async () => {
    await page.goto(BASE + '/')
    await page.fill('input:not([type="password"])', 'admin')
    await page.fill('input[type="password"]', process.env.PW)
    await page.keyboard.press('Enter')
    // Account with profiles: "Who's watching?" → the tests run in the main profile (main profile tile) so they see all libraries.
    // The API decides about profiles, not whatever is currently rendered (Home used to flash before the picker).
    await page.waitForSelector('.feed-rows, .profile-tile.main', { timeout: 20000 })
    const me = await api('/api/v1/me/profiles').catch(() => ({ profiles: [] }))
    if (me.profiles?.length) {
      await page.click('.profile-tile.main', { timeout: 20000 })
      if (me.owner?.hasPin) {
        // main profile with a PIN: the PIN comes from an environment variable, like the password
        if (!process.env.PIN) throw new Error('the main profile has a PIN, LUMAFRAME_E2E_PIN is missing')
        await page.fill('.pin-input', process.env.PIN, { timeout: 10000 })
        await page.click('.pin-box button.primary')
      }
    }
    await page.waitForSelector('.feed-rows', { timeout: 20000 })
    const after = await api('/api/v1/auth/me')
    if (after.profileId != null) throw new Error('the tests are not in the main profile: ' + after.profileName)
  })

  await check('playback from a library', async () => {
    const libraries = await api('/api/v1/libraries')
    const movies = libraries.find((l) => l.type === 'movies')
    const items = await api(`/api/v1/libraries/${movies.id}/items?limit=20`)
    const list = items.items ?? items
    const item = list.find((i) => i.kind === 'movie') ?? list[0]
    await page.goto(`${BASE}/#/play/${item.id}?t=0`)
    return `${item.title}: ${await playing(page)}`
  })

  await check('search with sources', async () => {
    await page.goto(BASE + '/#/search?q=' + encodeURIComponent('Anděl Páně'))
    await page.waitForFunction(() => !document.body.textContent.includes('Hledám na platformách'), null, { timeout: 40000 })
    await page.waitForSelector('.poster', { timeout: 10000 })
    const marks = await page.locator('.poster').first().locator('.source-mark').allTextContents()
    if (!marks.some((m) => m.includes('iVysílání'))) throw new Error('the iVysílání source is missing: ' + marks.join(', '))
    return marks.map((m) => m.trim()).join(' · ')
  })

  await check('VOD iVysílání', async () => {
    await page.locator('.poster').first().click()
    await page.locator('.hero2-actions a', { hasText: 'iVysílání' }).first().click()
    await page.locator('a.button.primary.big').first().click()
    return await playing(page)
  })

  await check('live TV', async () => {
    const channels = await api('/api/v1/live/channels')
    const station = channels.find((c) => c.name === 'ČT24') ?? channels[0]
    await page.goto(`${BASE}/#/live/${station.id}`)
    return `${station.name} (${channels.length} stanic): ${await playing(page)}`
  })

  await check('live TV administration', async () => {
    await page.goto(BASE + '/#/admin/live')
    await page.waitForSelector('.la-head [role=tab]', { timeout: 20000 })
    await page.click('button[role=tab]:nth-of-type(3)')
    await page.waitForSelector('.live-admin-list > li', { timeout: 20000 })
    return await page.locator('button[role=tab]:nth-of-type(3)').textContent()
  })

  if (errors.length) results.push({ name: 'page errors', ok: false, detail: errors.join(' | ') })
  await page.evaluate(async () => {
    const me = await (await fetch('/api/v1/auth/me')).json()
    await fetch('/api/v1/auth/logout', { method: 'POST', headers: { 'X-CSRF-Token': me.csrfToken } })
  }).catch(() => {})
  await browser.close()
  for (const r of results) console.log(`${r.ok ? 'OK  ' : 'CHYBA'} ${r.name}${r.ms ? ` (${(r.ms / 1000).toFixed(1)} s)` : ''}${r.detail ? ' – ' + r.detail : ''}`)
  process.exit(results.every((r) => r.ok) ? 0 : 1)
})()
