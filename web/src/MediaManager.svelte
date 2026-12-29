<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The Media manager: an overview of matching titles with the metadata provider and manual identification. -->
<script>
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'
  import EpisodeMapper from './EpisodeMapper.svelte'
  import MetadataEditor from './MetadataEditor.svelte'

  let { tx, libraries = [], view = 'media', selection = $bindable({ library: null, filter: 'all' }), ongo, onnotice, onerror } = $props()

  const FILTERS = ['all', 'matched', 'unmatched', 'mismatch', 'nonfo', 'manual']
  const PAGE = 100
  const usable = $derived(libraries.filter((l) => ['movies', 'shows', 'mixed'].includes(l.type)))
  const message = (e) => (e instanceof ApiError ? e.message : String(e))

  // Overview: counts by library.
  let summary = $state({})
  async function loadSummary() {
    const out = {}
    for (const l of usable) {
      try {
        out[l.id] = (await api.admin.mediaManager(l.id, { limit: 1 })).counts
      } catch (e) {
        onerror(message(e))
      }
    }
    summary = out
  }

  // Identification: the title list of the selected library.
  let rows = $state([])
  let counts = $state({})
  let search = $state('')
  let loading = $state(false)
  let more = $state(false)
  const library = $derived(usable.find((l) => l.id === selection.library) ?? usable[0])

  // A bulk action: selecting titles and reloading metadata and images one by one with progress; it can be interrupted.
  let picked = $state(new Set())
  let bulk = $state(null)
  const toggle = (id) => {
    const next = new Set(picked)
    next.has(id) ? next.delete(id) : next.add(id)
    picked = next
  }
  const allPicked = $derived(rows.length > 0 && rows.every((r) => picked.has(r.item.id)))
  const toggleAll = () => (picked = allPicked ? new Set() : new Set(rows.map((r) => r.item.id)))
  async function reloadPicked() {
    const ids = [...picked]
    bulk = { done: 0, total: ids.length, found: 0, stop: false }
    for (const id of ids) {
      if (bulk.stop) break
      try {
        if ((await api.admin.reloadItem(id)).found) bulk.found++
      } catch (e) {
        onerror(message(e))
        break
      }
      bulk.done++
    }
    onnotice(tx.media.bulkDone.replace('{done}', bulk.done).replace('{found}', bulk.found))
    bulk = null
    picked = new Set()
    loadRows()
  }

  // Identify from the title menu ⋯ (big test 27. 12.): the library, the title in the search and its identification window.
  let focusItem = null
  {
    const focus = JSON.parse(sessionStorage.getItem('lumaframe.mediaFocus') ?? 'null')
    sessionStorage.removeItem('lumaframe.mediaFocus')
    if (focus) {
      focusItem = focus.item
      search = focus.q ?? ''
      selection = { library: focus.library, filter: 'all' }
      if (view !== 'identify') queueMicrotask(() => ongo('identify'))
    }
  }

  async function loadRows(append = false) {
    if (!library) return
    loading = true
    try {
      const page = await api.admin.mediaManager(library.id, { filter: selection.filter, q: search.trim() || undefined, limit: PAGE, offset: append ? rows.length : 0 })
      rows = append ? [...rows, ...page.items] : page.items
      counts = page.counts
      more = page.items.length === PAGE
      const focused = focusItem && rows.find((r) => r.item.id === focusItem)
      if (focused) {
        focusItem = null
        identify(focused)
      }
    } catch (e) {
      onerror(message(e))
    } finally {
      loading = false
    }
  }

  $effect(() => {
    if (view === 'media') loadSummary()
  })
  $effect(() => {
    if (view === 'identify') {
      selection.library
      selection.filter
      picked = new Set()
      loadRows()
    }
  })

  const open = (libraryId, filter) => {
    selection = { library: libraryId, filter }
    ongo('identify')
  }
  let searchTimer
  const onSearch = () => {
    clearTimeout(searchTimer)
    searchTimer = setTimeout(() => loadRows(), 300)
  }

  const status = (r) =>
    r.manual ? 'manual' : !r.providerId ? 'unmatched' : r.localYear && r.matchedYear && Math.abs(r.localYear - r.matchedYear) > 1 ? 'mismatch' : 'matched'
  const tmdbUrl = (r) => `https://www.themoviedb.org/${r.item.kind === 'series' ? 'tv' : 'movie'}/${encodeURIComponent(r.providerId)}`

  // Okno identifikace.
  let target = $state(null)
  let query = $state('')
  let year = $state('')
  let provider = $state(null)
  let providers = $state({})
  let hits = $state([])
  let searching = $state(false)
  let saving = $state(false)

  function identify(r) {
    target = r
    query = r.localTitle
    year = r.localYear ? String(r.localYear) : ''
    hits = []
    runSearch()
  }
  async function runSearch() {
    if (!target || !query.trim()) return
    searching = true
    try {
      const res = await api.admin.identifySearch(target.item.id, { q: query.trim(), year: year || undefined, provider: provider ?? undefined })
      providers = res.providers
      provider ??= Object.keys(res.providers)[0] ?? null
      hits = res.results
    } catch (e) {
      onerror(message(e))
    } finally {
      searching = false
    }
  }
  async function assign(hit) {
    saving = true
    try {
      const res = await api.admin.identify(target.item.id, provider, hit.providerId)
      if (res.found) onnotice(tx.media.assigned.replace('{title}', hit.title))
      else onerror(tx.media.notFound)
      target = null
      loadRows()
    } catch (e) {
      onerror(message(e))
    } finally {
      saving = false
    }
  }
  async function unassign(r) {
    try {
      await api.admin.unidentify(r.item.id)
      onnotice(tx.media.unassigned)
      target = null
      loadRows()
    } catch (e) {
      onerror(message(e))
    }
  }
  const close = () => (target = null)
  // The series episodes window.
  let seriesFor = $state(null)
  // The metadata editing window.
  let editFor = $state(null)
</script>

<svelte:window onkeydown={(e) => e.key === 'Escape' && (editFor ? (editFor = null) : seriesFor ? (seriesFor = null) : close())} />

{#if !usable.length}
  <div class="panel empty-panel"><Icon name="film" size={28} /><p>{tx.media.noLibraries}</p></div>
{:else if view === 'media'}
  <p class="muted small mm-intro"><Icon name="info" size={16} />{tx.media.intro}</p>
  <section class="mm-grid">
    {#each usable as l (l.id)}
      {@const c = summary[l.id]}
      <article class="panel mm-card">
        <h3 class="panel-title"><Icon name={l.type === 'shows' ? 'tv' : 'film'} size={18} />{l.name}</h3>
        {#if c}
          <div class="mm-bar" aria-hidden="true">
            <span class="ok" style="flex: {c.matched - c.mismatch}"></span><span class="warn" style="flex: {c.mismatch}"></span><span class="bad" style="flex: {c.unmatched}"></span>
          </div>
          <ul class="mm-stats">
            {#each FILTERS as f}
              <li><button class="mm-stat {f}" onclick={() => open(l.id, f)}><span>{tx.media.filters[f]}</span><strong>{c[f] ?? 0}</strong></button></li>
            {/each}
          </ul>
        {:else}
          <p class="muted small">{tx.browse.loading}</p>
        {/if}
      </article>
    {/each}
  </section>
{:else}
  <div class="tabs mm-libs" role="tablist">
    {#each usable as l (l.id)}
      <button role="tab" aria-selected={library?.id === l.id} class:active={library?.id === l.id} onclick={() => (selection = { ...selection, library: l.id })}><Icon name={l.type === 'shows' ? 'tv' : 'film'} size={16} />{l.name}</button>
    {/each}
  </div>
  <div class="mm-toolbar">
    <div class="mm-filters">
      {#each FILTERS as f}
        <button class="chip {f}" class:active={selection.filter === f} onclick={() => (selection = { ...selection, filter: f })}>{tx.media.filters[f]} <span>{counts[f] ?? 0}</span></button>
      {/each}
    </div>
    <input class="mm-search" type="search" placeholder={tx.media.searchPlaceholder} bind:value={search} oninput={onSearch} />
  </div>

  {#if picked.size}
    <div class="mm-bulk" role="region" aria-label={tx.media.bulkTitle}>
      <strong>{tx.media.bulkSelected.replace('{n}', picked.size)}</strong>
      {#if bulk}
        <progress max={bulk.total} value={bulk.done}></progress>
        <span class="muted small">{bulk.done} / {bulk.total}</span>
        <button class="adm-btn ghost" onclick={() => (bulk.stop = true)} disabled={bulk.stop}>{tx.media.bulkStop}</button>
      {:else}
        <button class="adm-btn" onclick={reloadPicked}><Icon name="scan" size={16} />{tx.media.bulkReload}</button>
        <button class="adm-btn ghost" onclick={() => (picked = new Set())}>{tx.media.bulkClear}</button>
        <span class="muted small">{tx.media.bulkHelp}</span>
      {/if}
    </div>
  {/if}
  <div class="mm-table" role="table">
    <div class="mm-row head" role="row">
      <span role="columnheader" class="mm-pick"><input type="checkbox" checked={allPicked} onchange={toggleAll} aria-label={tx.media.bulkAll} disabled={!rows.length || bulk} /></span>
      <span role="columnheader">{tx.media.colLocal}</span><span role="columnheader">{tx.media.colMatched}</span><span role="columnheader">{tx.media.colStatus}</span><span></span>
    </div>
    {#each rows as r (r.item.id)}
      {@const st = status(r)}
      <div class="mm-row" role="row">
        <span role="cell" class="mm-pick"><input type="checkbox" checked={picked.has(r.item.id)} onchange={() => toggle(r.item.id)} aria-label={r.localTitle} disabled={bulk} /></span>
        <span class="mm-local" role="cell">
          <span class="mm-thumb">{#if r.item.image}<img src="{r.item.image}?width=80" alt="" loading="lazy" />{/if}</span>
          <span>
            <a href="#/item/{r.item.id}"><strong>{r.localTitle}</strong></a>{#if r.localYear} <span class="muted">({r.localYear})</span>{/if}
            <span class="muted small">{r.item.kind === 'series' ? tx.media.series : tx.media.movie} · {r.source === 'nfo' ? 'NFO' : tx.media.fromFilename}</span>
          </span>
        </span>
        <span class="mm-matched" role="cell">
          {#if r.providerId}
            <span>{r.matchedTitle ?? '—'}{#if r.matchedYear} <span class="muted">({r.matchedYear})</span>{/if}</span>
            <a class="muted small" href={tmdbUrl(r)} target="_blank" rel="noopener noreferrer">{r.provider?.toUpperCase()} {r.providerId} ↗</a>
          {:else}
            <span class="muted">—</span>
          {/if}
        </span>
        <span role="cell"><span class="mm-badge {st}">{tx.media.status[st]}</span></span>
        <span class="mm-actions" role="cell">
          <button class="adm-btn ghost" onclick={() => identify(r)}><Icon name="scan" size={16} />{tx.media.identify}</button>
          <button class="adm-btn ghost" onclick={() => (editFor = r)}><Icon name="edit" size={16} />{tx.media.edit}</button>
          {#if r.item.kind === 'series' && r.providerId}<button class="adm-btn ghost" onclick={() => (seriesFor = r)}><Icon name="episodes" size={16} />{tx.media.episodes}</button>{/if}
        </span>
      </div>
    {:else}
      <p class="muted mm-empty">{loading ? tx.browse.loading : tx.media.empty}</p>
    {/each}
  </div>
  {#if more}<div class="mm-more"><button class="adm-btn ghost" onclick={() => loadRows(true)} disabled={loading}>{tx.media.more}</button></div>{/if}
{/if}

{#if target}
  <div class="drawer-shade" onclick={close} role="presentation"></div>
  <div class="ext-modal-wrap">
    <div class="ext-modal" role="dialog" aria-modal="true" aria-labelledby="mm-title">
      <header class="ext-modal-head">
        <span class="ext-icon big"><Icon name={target.item.kind === 'series' ? 'tv' : 'film'} size={28} /></span>
        <div class="ext-card-title">
          <h2 id="mm-title">{tx.media.identifyTitle}</h2>
          <span class="muted small">{target.localTitle}{target.localYear ? ` (${target.localYear})` : ''} · {target.source === 'nfo' ? 'NFO' : tx.media.fromFilename}</span>
        </div>
        <button class="icon-btn" onclick={close} aria-label={tx.health.close}><Icon name="close" size={18} /></button>
      </header>
      <div class="ext-modal-body">
        {#if target.manual}
          <p class="mm-current"><Icon name="lock" size={16} />{tx.media.currentManual.replace('{id}', `${target.provider?.toUpperCase()} ${target.providerId}`)} <button class="link-btn" onclick={() => unassign(target)}>{tx.media.unassign}</button></p>
        {/if}
        <form class="mm-form" onsubmit={(e) => { e.preventDefault(); runSearch() }}>
          <label class="field mm-q"><span>{tx.media.query}</span><input bind:value={query} /></label>
          <label class="field mm-y"><span>{tx.media.year}</span><input bind:value={year} inputmode="numeric" maxlength="4" /></label>
          {#if Object.keys(providers).length > 1}
            <label class="field"><span>{tx.media.provider}</span><select bind:value={provider}>{#each Object.entries(providers) as [id, name]}<option value={id}>{name}</option>{/each}</select></label>
          {/if}
          <button class="adm-btn primary" disabled={searching}><Icon name="scan" size={16} />{searching ? tx.media.searching : tx.media.search}</button>
        </form>
        <p class="muted small">{tx.media.idHint}</p>
        <ul class="mm-hits">
          {#each hits as h (h.providerId)}
            <li>
              <span class="mm-poster">{#if h.image}<img src={h.image} alt="" loading="lazy" />{/if}</span>
              <span class="mm-hit-text">
                <strong>{h.title}{#if h.year} <span class="muted">({h.year})</span>{/if}</strong>
                {#if h.originalTitle}<span class="muted small">{h.originalTitle}</span>{/if}
                {#if h.overview}<span class="small mm-overview">{h.overview}</span>{/if}
                <a class="muted small" href="https://www.themoviedb.org/{target.item.kind === 'series' ? 'tv' : 'movie'}/{h.providerId}" target="_blank" rel="noopener noreferrer">TMDB {h.providerId} ↗</a>
              </span>
              <button class="adm-btn primary" onclick={() => assign(h)} disabled={saving}><Icon name="check" size={16} />{tx.media.assign}</button>
            </li>
          {:else}
            <li class="muted">{searching ? tx.media.searching : tx.media.noHits}</li>
          {/each}
        </ul>
      </div>
      <footer class="ext-modal-foot"><span class="spacer"></span><button class="adm-btn ghost" onclick={close}>{tx.health.close}</button></footer>
    </div>
  </div>
{/if}

{#if seriesFor}
  <EpisodeMapper {tx} series={seriesFor} onclose={() => { seriesFor = null; loadRows() }} {onnotice} {onerror} />
{/if}

{#if editFor}
  <MetadataEditor {tx} row={editFor} onclose={() => (editFor = null)} onsaved={() => loadRows()} {onnotice} {onerror} />
{/if}
