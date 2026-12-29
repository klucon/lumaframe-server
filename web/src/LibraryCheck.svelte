<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Media manager: the library check – findings by kind, ignoring, moving to Identification. Deletes nothing. -->
<script>
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'
  import { plural } from './i18n.js'

  let { tx, libraries = [], selection = $bindable({ library: null, filter: 'all' }), ongo, onnotice, onerror } = $props()
  let libraryId = $state(null)
  const library = $derived(libraries.find((l) => l.id === libraryId) ?? libraries[0])
  let report = $state(null)
  let loading = $state(false)
  let only = $state(null)
  let showIgnored = $state(false)
  const message = (e) => (e instanceof ApiError ? e.message : String(e))

  // The order of kinds: first what requires action.
  const ORDER = ['duplicate', 'missing-episodes', 'unmatched', 'provider-year', 'year-mismatch', 'non-canonical', 'no-episodes', 'unplaced-file', 'probe-failed', 'no-audio', 'video-transcode', 'audio-transcode', 'container-unusual', 'mojibake-nfo', 'nfo-wrong-kind', 'missing-poster', 'missing-fanart', 'missing-nfo', 'multiple-files', 'orphan-subtitle', 'empty-folder']
  const rank = (c) => (ORDER.indexOf(c) + 1 || 99)

  async function load(refresh = false) {
    if (!library) return
    const id = library.id
    loading = true
    if (report?.libraryId !== id) report = null // hide results of another library right away
    try {
      const res = await api.admin.libraryCheck(id, refresh)
      if (library?.id === id) report = { ...res, libraryId: id } // drop a late response after switching the library
    } catch (e) {
      onerror(message(e))
    } finally {
      loading = false
    }
  }
  $effect(() => {
    library?.id
    only = null
    load()
  })

  const groups = $derived.by(() => {
    if (!report) return []
    const map = new Map()
    for (const f of report.findings) {
      if (f.ignored && !showIgnored) continue
      if (only && f.code !== only) continue
      if (!map.has(f.code)) map.set(f.code, [])
      map.get(f.code).push(f)
    }
    return [...map.entries()].sort((a, b) => rank(a[0]) - rank(b[0]))
  })
  const ignoredCount = $derived(report?.findings.filter((f) => f.ignored).length ?? 0)
  const codes = $derived(Object.entries(report?.counts ?? {}).sort((a, b) => rank(a[0]) - rank(b[0])))
  const label = (code) => tx.check.codes[code] ?? tx.health.codes[code] ?? code

  function detail(f) {
    if (!f.detail) return ''
    if (f.code === 'missing-episodes') {
      const [season, missing, aired, list] = f.detail.split('|')
      const s = Number(season.slice(1))
      if (!list) return tx.check.wholeSeason.replace('{s}', s).replace('{n}', plural(tx.catalog.episodes, Number(aired)))
      const eps = list.split(',').map((e) => `E${String(e).padStart(2, '0')}`)
      return tx.check.someEpisodes.replace('{s}', s).replace('{missing}', missing).replace('{aired}', aired).replace('{list}', eps.slice(0, 12).join(', ') + (eps.length > 12 ? ' …' : ''))
    }
    if (f.code === 'multiple-files') return plural(tx.check.files, Number(f.detail))
    if (f.code === 'duplicate') return f.detail.replace(/^tmdb /, 'TMDB ')
    if (f.code === 'provider-year') {
      const [own, theirs] = f.detail.split(' ≠ ')
      return tx.check.yearDiff.replace('{own}', own).replace('{theirs}', theirs)
    }
    return f.detail
  }

  async function ignore(f, value) {
    try {
      await api.admin.ignoreFinding(library.id, f.code, f.key, value)
      onnotice(value ? tx.check.ignoredNotice : tx.check.unignoredNotice)
      load()
    } catch (e) {
      onerror(message(e))
    }
  }
  // Moving to Identification with a filter by the finding kind.
  const IDENTIFY = { unmatched: 'unmatched', 'provider-year': 'mismatch', 'year-mismatch': 'all', 'non-canonical': 'all', duplicate: 'all', 'missing-episodes': 'all' }
  function identify(f) {
    selection = { library: library.id, filter: IDENTIFY[f.code] ?? 'all' }
    ongo('identify')
  }
</script>

{#if !libraries.length}
  <div class="panel empty-panel"><Icon name="libraries" size={28} /><p>{tx.media.noLibraries}</p></div>
{:else}
  <div class="tabs mm-libs" role="tablist">
    {#each libraries as l (l.id)}
      <button role="tab" aria-selected={library?.id === l.id} class:active={library?.id === l.id} onclick={() => (libraryId = l.id)}>{l.name}</button>
    {/each}
  </div>
  <div class="mm-toolbar">
    <div class="mm-filters">
      <button class="chip" class:active={!only} onclick={() => (only = null)}>{tx.media.filters.all} <span>{codes.reduce((a, [, n]) => a + n, 0)}</span></button>
      {#each codes as [code, n] (code)}
        <button class="chip" class:active={only === code} onclick={() => (only = only === code ? null : code)}>{label(code)} <span>{n}</span></button>
      {/each}
    </div>
    <div class="chk-actions">
      {#if ignoredCount}<label class="check small"><input type="checkbox" bind:checked={showIgnored} />{tx.check.showIgnored.replace('{n}', ignoredCount)}</label>{/if}
      <button class="adm-btn ghost" onclick={() => load(true)} disabled={loading}><Icon name="scan" size={16} />{loading ? tx.check.running : tx.check.rerun}</button>
    </div>
  </div>
  <p class="muted small mm-intro"><Icon name="info" size={16} />{tx.check.intro}</p>

  {#if !report}
    <p class="muted">{tx.check.running}</p>
  {:else if !groups.length}
    <div class="panel empty-panel"><Icon name="check" size={28} /><p>{tx.check.ok}</p></div>
  {:else}
    {#each groups as [code, items] (code)}
      <section class="chk-group">
        <h3>{label(code)} <span class="muted small">{items.length}</span></h3>
        {#if tx.check.hints[code]}<p class="muted small">{tx.check.hints[code]}</p>{/if}
        <ul class="chk-list">
          {#each items as f (f.code + f.key)}
            <li class:ignored={f.ignored}>
              <span class="chk-main">
                {#if f.itemId}<a href="#/item/{f.itemId}"><strong>{f.title ?? f.path}</strong></a>{:else}<code class="small">{f.path}</code>{/if}
                {#if detail(f)}<span class="muted small">{detail(f)}</span>{/if}
                {#if f.related.length}<span class="small">{tx.check.related} {#each f.related as r, i}{i ? ', ' : ''}<a href="#/item/{r}">#{r}</a>{/each}</span>{/if}
                {#if f.itemId && f.path}<code class="muted small chk-path">{f.path}</code>{/if}
              </span>
              <span class="chk-btns">
                {#if f.itemId && IDENTIFY[f.code]}<button class="adm-btn ghost" onclick={() => identify(f)}><Icon name="edit" size={16} />{tx.check.openIdentify}</button>{/if}
                {#if f.ignored}
                  <button class="adm-btn ghost" onclick={() => ignore(f, false)}>{tx.check.unignore}</button>
                {:else}
                  <button class="adm-btn ghost" onclick={() => ignore(f, true)}>{tx.check.ignore}</button>
                {/if}
              </span>
            </li>
          {/each}
        </ul>
      </section>
    {/each}
  {/if}
{/if}
