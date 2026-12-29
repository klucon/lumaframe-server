<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The Radio library (big test 28. 12.): stations of internet radio add-ons by category; a station plays in the audio bar,
     so it keeps playing while browsing. Separate from live TV – no guide, no recordings. -->
<script>
  import { plural } from './i18n.js'
  import { api, ApiError } from './api.js'
  import Icon from './Icon.svelte'
  import { audio, playRadio } from './audio.svelte.js'

  let { tx, library } = $props()
  const t = $derived(tx.radio)
  let stations = $state(null)
  let error = $state('')
  let category = $state('')
  let filter = $state('')
  const FAVORITES = '__oblibene'
  let favoriteIds = $state(new Set())
  // A missing or broken logo: a tile with initials in a colour from the name (big test 28. 12.).
  let broken = $state(new Set())
  const initials = (name) => name.split(/\s+/).filter((w) => /\p{L}|\d/u.test(w[0] ?? '')).slice(0, 2).map((w) => w[0]).join('').toUpperCase() || '♪'
  const hue = (name) => [...name].reduce((h, c) => (h * 31 + c.charCodeAt(0)) % 360, 7)
  // The best quality the station offers: FLAC, otherwise the highest bitrate.
  function quality(s) {
    const a = (s.audio ?? []).filter((x) => x.codec || x.bitrate)
    if (!a.length) return ''
    const best = a.find((x) => x.codec === 'flac') ?? a.reduce((x, y) => ((y.bitrate ?? 0) > (x.bitrate ?? 0) ? y : x))
    return [best.codec?.toUpperCase(), best.codec !== 'flac' && best.bitrate ? `${best.bitrate} kb/s` : null].filter(Boolean).join(' ')
  }
  const fold = (s) => s.normalize('NFD').replace(/\p{Diacritic}/gu, '').toLowerCase()

  Promise.all([api.radio.stations(), api.favorites.list().catch(() => ({ stations: [] }))])
    .then(([s, f]) => {
      favoriteIds = new Set(f.stations)
      stations = s
    })
    .catch((e) => (error = e instanceof ApiError ? e.message : String(e)))

  const categories = $derived.by(() => {
    const found = new Map()
    for (const s of stations ?? []) for (const g of s.categories) if (!found.has(g.id)) found.set(g.id, g)
    return [...found.values()].sort((a, b) => (a.position ?? 0) - (b.position ?? 0))
  })
  // Favourite stations first, the rest in the server's order.
  const shown = $derived(
    (stations ?? [])
      .filter((s) => (!category || (category === FAVORITES ? favoriteIds.has(s.id) : s.categories.some((g) => g.id === category))) && (!filter || fold(s.name).includes(fold(filter))))
      .sort((a, b) => Number(favoriteIds.has(b.id)) - Number(favoriteIds.has(a.id))),
  )
  const playingId = $derived(audio.mode === 'radio' && audio.item ? audio.chapters[audio.index]?.stationId : null)

  async function toggleFavorite(e, s) {
    e.stopPropagation()
    const on = !favoriteIds.has(s.id)
    const next = new Set(favoriteIds)
    if (on) next.add(s.id)
    else next.delete(s.id)
    favoriteIds = next
    await api.favorites.station(s.id, on).catch(() => {})
  }
</script>

<header class="browse-head">
  <div><h1>{library.name}</h1><p class="muted">{stations ? plural(t.count, stations.length, tx.locale) : tx.browse.loading}</p></div>
  {#if stations?.length}<div class="live-head-tools"><input class="live-filter" type="search" placeholder={t.filter} bind:value={filter} /></div>{/if}
</header>
{#if error}<p class="error banner">{error}</p>{/if}
{#if categories.length > 1 || favoriteIds.size}
  <div class="chips genre-filter" role="group" aria-label={t.categories}>
    <button class="chip" class:active={!category} aria-pressed={!category} onclick={() => (category = '')}>{t.all}</button>
    {#if favoriteIds.size}<button class="chip fav-chip" class:active={category === FAVORITES} aria-pressed={category === FAVORITES} onclick={() => (category = FAVORITES)}><Icon name="heart" size={14} />{t.favorites}</button>{/if}
    {#each categories as { id, name } (id)}
      <button class="chip" class:active={category === id} aria-pressed={category === id} onclick={() => (category = id)}>{name}</button>
    {/each}
  </div>
{/if}
{#if stations && !stations.length}
  <div class="empty"><strong>{t.emptyTitle}</strong><p class="muted">{t.emptyText}</p></div>
{:else}
  <div class="live-grid radio-grid">
    {#each shown as s (s.id)}
      <div class="live-tile radio-tile" class:playing={playingId === s.id} role="button" tabindex="0" aria-label={t.play.replace('{name}', s.name)}
        onclick={() => playRadio(s, shown, library)} onkeydown={(e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); playRadio(s, shown, library) } }}>
        <span class="live-logo">{#if s.logo && !broken.has(s.id)}<img src={s.logo} alt="" loading="lazy" onerror={() => (broken = new Set(broken).add(s.id))} />{:else}<span class="radio-initials" style:--hue={hue(s.name)}>{initials(s.name)}</span>{/if}</span>
        <span class="live-name">{s.name}</span>
        {#if quality(s)}<span class="radio-format small">{quality(s)}</span>{/if}
        {#if playingId === s.id}<span class="radio-on small">{audio.playing ? t.playing : t.paused}</span>{/if}
        <button class="live-fav" class:on={favoriteIds.has(s.id)} aria-pressed={favoriteIds.has(s.id)} aria-label={t.favorite} onclick={(e) => toggleFavorite(e, s)}><Icon name="heart" size={16} /></button>
      </div>
    {/each}
  </div>
{/if}
