<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The Live TV library: channels by category, a selection starts the player. -->
<script>
  import { plural } from './i18n.js'
  import { readStored, writeStored } from './storage.js'
  import { api, ApiError } from './api.js'
  import Icon from './Icon.svelte'
  import LiveGuideGrid from './LiveGuideGrid.svelte'
  import LiveRecordings from './LiveRecordings.svelte'
  import LiveReminders from './LiveReminders.svelte'

  let { tx, library } = $props()
  let channels = $state(null)
  let error = $state('')
  let category = $state('')
  const FAVORITES = '__oblibene'
  let filter = $state('')
  // Guide (time grid) – the default, or channels.
  let view = $state('guide')
  // The Recordings tab only for those who may record.
  let canRecord = $state(false)
  api.live.recordings().then((r) => (canRecord = r.allowed)).catch(() => {})
  const fold = (t) => t.normalize('NFD').replace(/\p{Diacritic}/gu, '').toLowerCase()

  // Favourite channels at the top – in the list and in the guide.
  let favoriteIds = $state(new Set())
  Promise.all([api.live.channels(), api.favorites.list().catch(() => ({ stations: [] }))])
    .then(([c, f]) => {
      favoriteIds = new Set(f.stations)
      channels = c
    })
    .catch((e) => (error = e instanceof ApiError ? e.message : String(e)))
  // Hide channels that did not broadcast even at the last source check – the viewer's choice in this browser.
  const HIDE_OFF_AIR = 'lumaframe.live.hideOffAir'
  let hideOffAir = $state(readStored(HIDE_OFF_AIR) === '1')
  $effect(() => writeStored(HIDE_OFF_AIR, hideOffAir ? '1' : '0'))
  const offAirCount = $derived((channels ?? []).filter((c) => c.offAir).length)
  // The server decides the order: channels with a number by number, below them those without a number alphabetically (as in the apps).
  const ordered = $derived((channels ?? []).filter((c) => !hideOffAir || !c.offAir))
  async function toggleFavorite(e, c) {
    e.preventDefault()
    e.stopPropagation()
    const on = !favoriteIds.has(c.id)
    const next = new Set(favoriteIds)
    if (on) next.add(c.id)
    else next.delete(c.id)
    favoriteIds = next
    await api.favorites.station(c.id, on).catch(() => {})
  }
  // On now: the guide from XMLTV, refreshed every minute.
  let now = $state({})
  let clock = $state(Date.now())
  const loadNow = () => api.live.now().then((list) => (now = Object.fromEntries(list.map((n) => [n.channelId, n])))).catch(() => {})
  loadNow()
  $effect(() => {
    const t = setInterval(() => {
      clock = Date.now()
      if (Object.values(now).some((n) => n.now && Date.parse(n.now.stop) < clock)) loadNow()
    }, 60000)
    return () => clearInterval(t)
  })
  const progress = (p) => Math.min(100, Math.max(0, ((clock - Date.parse(p.start)) / (Date.parse(p.stop) - Date.parse(p.start))) * 100))

  // The administrator's custom categories in their order; provider categories have no order and follow the channels.
  const categories = $derived.by(() => {
    const found = new Map()
    for (const c of channels ?? []) for (const g of c.categories) if (!found.has(g.id)) found.set(g.id, g)
    return [...found.values()].sort((a, b) => (a.position ?? 0) - (b.position ?? 0))
  })
  const shown = $derived(
    ordered.filter((c) => (!category || (category === FAVORITES ? favoriteIds.has(c.id) : c.categories.some((g) => g.id === category))) && (!filter || fold(c.name).includes(fold(filter)))),
  )
</script>

<svelte:window onlf-changed={() => api.favorites.list().then((f) => (favoriteIds = new Set(f.stations)), () => {})} />

<header class="browse-head">
  <div><h1>{library.name}</h1><p class="muted">{channels ? plural(tx.live.count, channels.length, tx.locale) : tx.live.loading}</p></div>
  <div class="live-head-tools">
    <div class="tabs" role="tablist">
      <button role="tab" aria-selected={view === 'channels'} class:active={view === 'channels'} onclick={() => (view = 'channels')}>{tx.live.channels}</button>
      <button role="tab" aria-selected={view === 'guide'} class:active={view === 'guide'} onclick={() => (view = 'guide')}>{tx.live.guide}</button>
      <button role="tab" aria-selected={view === 'reminders'} class:active={view === 'reminders'} onclick={() => (view = 'reminders')}>{tx.live.reminders}</button>
      {#if canRecord}<button role="tab" aria-selected={view === 'recordings'} class:active={view === 'recordings'} onclick={() => (view = 'recordings')}>{tx.recordings.title}</button>{/if}
    </div>
    {#if offAirCount && (view === 'guide' || view === 'channels')}<label class="live-hide-off small"><input type="checkbox" bind:checked={hideOffAir} /> {tx.live.hideOffAir.replace('{n}', offAirCount)}</label>{/if}
    {#if view === 'channels'}<input class="live-filter" type="search" placeholder={tx.live.filter} bind:value={filter} />{/if}
  </div>
</header>
<!-- A channel loading error is visible on every tab, not only in the channel list -->
{#if error && view !== 'channels'}<p class="error banner">{error}</p>{/if}
{#if view === 'guide'}
  <LiveGuideGrid {tx} channels={ordered} />
{:else if view === 'reminders'}
  <LiveReminders {tx} {channels} />
{:else if view === 'recordings'}
  <LiveRecordings {tx} {channels} />
{:else}
{#if error}<p class="error banner">{error}</p>{/if}
{#if categories.length > 1}
  <div class="chips genre-filter" role="group" aria-label={tx.live.categories}>
    <button class="chip" class:active={!category} aria-pressed={!category} onclick={() => (category = '')}>{tx.live.all}</button>
    {#if favoriteIds.size}<button class="chip fav-chip" class:active={category === FAVORITES} aria-pressed={category === FAVORITES} onclick={() => (category = FAVORITES)}><Icon name="heart" size={14} />{tx.favorites.stations}</button>{/if}
    {#each categories as { id, name } (id)}
      <button class="chip" class:active={category === id} aria-pressed={category === id} onclick={() => (category = id)}>{name}</button>
    {/each}
  </div>
{/if}
{#if channels && !channels.length}
  <div class="empty"><strong>{tx.live.emptyTitle}</strong><p class="muted">{tx.live.emptyText}</p></div>
{:else}
  <div class="live-grid">
    {#each shown as c (c.id)}
      <a class="live-tile" class:off-air={c.offAir} href="#/live/{c.id}" title={c.offAir ? tx.live.offAirHint : null}>
        <span class="live-logo">{#if c.logo}<img src={c.logo} alt="" loading="lazy" />{:else}<span>{c.name.slice(0, 2)}</span>{/if}</span>
        <span class="live-name">{#if c.number != null}<span class="live-num">{c.number}</span>{/if}{c.name}</span>
        <button class="live-fav" class:on={favoriteIds.has(c.id)} aria-pressed={favoriteIds.has(c.id)} aria-label={tx.favorites.station} onclick={(e) => toggleFavorite(e, c)}><Icon name="heart" size={16} /></button>
        {#if c.offAir}<span class="live-off small">{tx.live.offAir}</span>{/if}
        {#if now[c.id]?.now}
          <span class="live-now" title={now[c.id].now.title}>{now[c.id].now.title}</span>
          <span class="live-progress"><span style="width: {progress(now[c.id].now)}%"></span></span>
        {/if}
      </a>
    {/each}
  </div>
{/if}
{/if}
